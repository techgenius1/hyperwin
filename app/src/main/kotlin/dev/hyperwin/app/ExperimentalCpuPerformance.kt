package dev.hyperwin.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.StringRes
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Explicit opt-in only. The Windows service stays demand-start, even when the preference is on. */
object ExperimentalCpuPerformance {
    const val KEY = "experimentalCpuPerformance"
    private const val TAG = "HyperWinCpu"
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "hw-cpu-setting").apply { isDaemon = true } }
    private val revision = AtomicLong()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Int) -> Unit>()
    @Volatile @StringRes var statusRes: Int = R.string.cpu_perf_status_off
        private set
    @Volatile private var wanted = false

    fun enabled(ctx: Context) = ctx.getSharedPreferences("hyperwin", Context.MODE_PRIVATE).getBoolean(KEY, false)
    fun statusText(ctx: Context): String = ctx.getString(statusRes)
    fun listen(listener: (Int) -> Unit) { listeners.add(listener); listener(statusRes) }
    fun unlisten(listener: (Int) -> Unit) { listeners.remove(listener) }
    private fun publish(@StringRes resId: Int) {
        statusRes = resId
        main.post { listeners.forEach { it(statusRes) } }
    }
    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("hyperwin", Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        sync(ctx)
    }
    fun disconnected() {
        revision.incrementAndGet()
        publish(if (wanted) R.string.cpu_perf_status_waiting else R.string.cpu_perf_status_off)
    }
    fun sync(context: Context) {
        val ctx = context.applicationContext
        wanted = enabled(ctx)
        val on = wanted
        val ticket = revision.incrementAndGet()
        if (!GuestAgent.connected) {
            publish(if (on) R.string.cpu_perf_status_will_apply else R.string.cpu_perf_status_off)
            return
        }
        publish(if (on) R.string.cpu_perf_status_enabling else R.string.cpu_perf_status_disabling)
        work.execute {
            fun current() = ticket == revision.get() && GuestAgent.connected
            if (!current()) return@execute
            try {
                val script = ctx.assets.open("machine/guest/gpu/cpu-performance/toggle.ps1").bufferedReader().use { it.readText() }
                if (on) {
                    check(GuestAgent.push(ctx.assets.open("machine/guest/gpu/cpu-performance/hwcpufreq.sys"), "C:\\HyperWin\\hwcpufreq.next.sys"))
                    if (!current()) return@execute
                }
                if (!current()) return@execute
                val command = "& {\n$script\n}${if (on) " -Enable" else ""}"
                val encoded = android.util.Base64.encodeToString(command.toByteArray(Charsets.UTF_16LE), android.util.Base64.NO_WRAP)
                val done = CountDownLatch(1)
                var result = -1
                val id = GuestAgent.exec("powershell -NoProfile -ExecutionPolicy Bypass -EncodedCommand $encoded",
                    onExit = { result = it; done.countDown() })
                val finished = done.await(45, TimeUnit.SECONDS)
                if (!finished) GuestAgent.forgetCompletion(id)
                if (!current()) return@execute
                if (finished && result == 0) publish(if (on) R.string.cpu_perf_status_active else R.string.cpu_perf_status_off)
                else publish(if (on) R.string.cpu_perf_status_failed_start else R.string.cpu_perf_status_failed_stop)
                Log.i(TAG, "CPU performance requested=$on exit=$result completed=$finished")
            } catch (e: Exception) {
                Log.w(TAG, "Could not apply CPU performance setting", e)
                if (current()) publish(R.string.cpu_perf_status_failed_apply)
            }
        }
    }
}
