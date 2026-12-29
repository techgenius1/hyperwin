package dev.hyperwin.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The phone's battery for Windows: eight words in the shared window that guest/efi/battery_ssdt.asl reads. */
object BatteryBridge {
    private const val OFFSET = 0xC00000          // HW_BATTERY (include/hw_abi.h)
    private const val MAGIC = 0x54414248         // "HBAT"
    private const val NOMINAL_VOLTS = 3.85
    private var receiver: BroadcastReceiver? = null
    private var context: Context? = null
    @Volatile private var running = false
    private var syncThread: Thread? = null
    private var fixedFullMwh = 0
    private var lastKey = Int.MIN_VALUE

    /** Writes the battery now, so Windows finds it as it boots, and again on every change until [stop]. */
    fun start(ctx: Context, window: ByteBuffer) {
        stop()
        val app = ctx.applicationContext
        val words = window.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        fixedFullMwh = 0
        lastKey = Int.MIN_VALUE
        running = true
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> {
                        val sticky = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                        if (sticky != null) write(c, words, sticky, forcePlugged = true)
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        val sticky = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                        if (sticky != null) write(c, words, sticky, forcePlugged = false)
                    }
                    else -> write(c, words, intent)
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        // A sticky broadcast: the current state comes back at once.
        app.registerReceiver(r, filter)?.let { write(app, words, it) }
        receiver = r
        context = app
        syncThread = Thread({
            while (running) {
                try {
                    Thread.sleep(10_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running) break
                val sticky = runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
                if (sticky != null) write(app, words, sticky, checkCapacityProperty = true)
            }
        }, "hw-battery-sync").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        syncThread?.interrupt()
        syncThread = null
        receiver?.let { r -> runCatching { context?.unregisterReceiver(r) } }
        receiver = null
        context = null
        fixedFullMwh = 0
        lastKey = Int.MIN_VALUE
    }

    @Synchronized
    private fun write(
        ctx: Context,
        words: ByteBuffer,
        intent: Intent,
        forcePlugged: Boolean? = null,
        checkCapacityProperty: Boolean = false,
    ) {
        val manager = ctx.getSystemService(BatteryManager::class.java)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        var percent = (intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale).coerceIn(0, 100)
        if (checkCapacityProperty) {
            val propCap = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (propCap in 0..100) percent = propCap
        }
        var status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
        val plugged = forcePlugged ?: (intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        if (forcePlugged == true && status != BatteryManager.BATTERY_STATUS_FULL) {
            status = BatteryManager.BATTERY_STATUS_CHARGING
        } else if (forcePlugged == false) {
            status = BatteryManager.BATTERY_STATUS_DISCHARGING
        }
        val millivolts = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 3850)
        // Latch full capacity once per VM session so Windows' cached _BIF FullChargeCapacity never drifts.
        if (fixedFullMwh == 0) {
            val microAmpHours = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            fixedFullMwh = if (microAmpHours > 0 && percent >= 5) {
                (microAmpHours / 1000.0 * 100 / percent * NOMINAL_VOLTS).toInt().coerceIn(10_000, 40_000)
            } else {
                18_500
            }
        }
        val full = fixedFullMwh
        val microAmps = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val milliwatts = if (microAmps == Int.MIN_VALUE || microAmps == 0) -1     // unknown
            else (kotlin.math.abs(microAmps.toLong()) * millivolts / 1_000_000L).toInt()
        val state = when {
            status == BatteryManager.BATTERY_STATUS_CHARGING -> 2
            !plugged || status == BatteryManager.BATTERY_STATUS_DISCHARGING -> if (percent <= 5) 1 or 4 else 1
            else -> 0
        }
        val values = intArrayOf(state, (full.toLong() * percent / 100).toInt(), milliwatts, millivolts, full, full, if (plugged) 1 else 0)
        values.forEachIndexed { i, v -> words.putInt(OFFSET + 4 * (i + 1), v) }
        words.putInt(OFFSET, MAGIC)
        val key = (percent shl 4) or (state shl 1) or (if (plugged) 1 else 0)
        if (key != lastKey) {
            lastKey = key
            GuestAgent.notifyBatteryChanged()
        }
    }
}
