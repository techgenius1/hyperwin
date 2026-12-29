package dev.hyperwin.app

import android.app.ActivityManager
import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.LocaleList
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.hyperwin.app.Ui.dp
import dev.hyperwin.app.Ui.setSummary
import dev.hyperwin.app.Ui.spaced
import dev.hyperwin.app.Ui.themeColor
import com.google.android.material.R as M

/** The settings screen: start Windows on the left, what can be changed on the right. */
class HomeScreen(
    private val ctx: Context,
    private val prefs: SharedPreferences,
    private val actions: Actions,
) {
    private val liveOptionTag = "hyperwin.settings.liveOption"

    interface Actions {
        fun startOrReturn()
        fun shutDown()
        fun forceStop()
        fun showLogs()
        fun reinstall()
        fun importDriver()
        fun importDxvk()
        fun updateGuestDrivers()
        fun onScreenSizeChanged()
    }

    private val title = Ui.text(ctx, M.attr.textAppearanceDisplaySmall)
    private val status = Ui.text(ctx, M.attr.textAppearanceBodyLarge, M.attr.colorOnSurfaceVariant).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val specs = Ui.text(ctx, M.attr.textAppearanceBodyMedium, M.attr.colorOnSurfaceVariant)
    private val primary: MaterialButton = Ui.button(ctx, ctx.getString(R.string.btn_start_windows), icon = R.drawable.ic_play) { actions.startOrReturn() }
    private val shutDown: MaterialButton = Ui.button(ctx, ctx.getString(R.string.btn_shut_down), M.attr.materialButtonOutlinedStyle, R.drawable.ic_power) { actions.shutDown() }
    private val restartNote = Ui.text(ctx, M.attr.textAppearanceBodySmall, M.attr.colorOnSurfaceVariant,
        ctx.getString(R.string.home_restart_note))
    private val settings = Ui.column(ctx)

    val view: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(themeColor(M.attr.colorSurface))
        val left = Ui.column(ctx,
            Ui.text(ctx, M.attr.textAppearanceLabelLarge, M.attr.colorPrimary, "HYPERWIN").apply { letterSpacing = 0.12f },
            title.spaced(8),
            status.spaced(4),
            specs.spaced(12),
            primary.spaced(28),
            shutDown.spaced(8),
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(32), ctx.dp(16), ctx.dp(24), ctx.dp(16))
        }
        addView(left, LinearLayout.LayoutParams(0, Ui.MATCH, 0.38f))
        addView(ScrollView(ctx).apply {
            isFillViewport = true
            clipToPadding = false
            addView(settings.apply { setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(24), ctx.dp(32)) })
        }, LinearLayout.LayoutParams(0, Ui.MATCH, 0.62f))
    }

    /** Rebuilds the settings for the active machine and the VM's state. */
    fun refresh(running: Boolean, statusText: String) {
        val machine = Machine.active(ctx)
        title.text = machine?.name ?: ctx.getString(R.string.common_windows)
        status.text = statusText
        primary.text = ctx.getString(if (running) R.string.btn_return_to_windows else R.string.btn_start_windows)
        primary.isEnabled = machine?.prepared == true
        shutDown.visibility = if (running) View.VISIBLE else View.GONE
        settings.removeAllViews()
        if (machine == null) return
        showSpecs(machine)
        listOf(
            "display" to display(machine),
            "graphics" to graphics(),
            "input" to input(),
            "debloat" to debloat(machine),
            "network" to network(machine),
            "files" to files(),
            "performance" to performance(machine),
            "startup" to startup(),
            "language" to language(),
            "advanced" to advanced(running, machine),
            "about" to about(),
        ).map { (key, section) ->
            preserveLiveOptions(section, key)
        }.forEach {
            settings.addView(it, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        }
        restartNote.visibility = if (running) View.VISIBLE else View.GONE
        settings.addView(restartNote.apply { setPadding(ctx.dp(20), ctx.dp(16), ctx.dp(20), 0) })
    }

    fun setStatus(text: String) { status.text = text }

    /** Hides non-live details behind a clear action; live controls stay in the section body. */
    private fun preserveLiveOptions(section: View, key: String): View {
        val sectionColumn = section as? LinearLayout ?: return section
        if (sectionColumn.childCount < 2) return section
        val titleView = sectionColumn.getChildAt(0) as? android.widget.TextView ?: return section
        val card = sectionColumn.getChildAt(1) as? android.view.ViewGroup ?: return section
        val rowsColumn = card.getChildAt(0) as? LinearLayout ?: return section
        val rows = (0 until rowsColumn.childCount).map { rowsColumn.getChildAt(it) }
        val liveRows = rows.filter { it.tag == liveOptionTag }
        val detailRows = rows.filterNot { it.tag == liveOptionTag }
        // A disclosure only helps when it hides a real group, not one lone row.
        if (detailRows.size < 2) return section

        val title = titleView.text.toString()
        val stateKey = "settings.section.$key.expanded"
        var expanded = prefs.getBoolean(stateKey, false)
        rowsColumn.removeAllViews()
        card.removeView(rowsColumn)
        val details = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            detailRows.forEach { addView(it, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)) }
            visibility = if (expanded) View.VISIBLE else View.GONE
        }
        val toggle = MaterialButton(ctx, null, M.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            cornerRadius = ctx.dp(14)
            minimumHeight = ctx.dp(52)
            minHeight = ctx.dp(52)
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            text = sectionToggleLabel(title, expanded)
            contentDescription = text
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ctx.dp(4), 0, ctx.dp(4))
            liveRows.forEach { addView(it, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)) }
            addView(details, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
            addView(toggle, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply {
                marginStart = ctx.dp(16)
                marginEnd = ctx.dp(16)
                topMargin = ctx.dp(8)
                bottomMargin = ctx.dp(4)
            })
        }
        card.addView(body, android.view.ViewGroup.LayoutParams(Ui.MATCH, Ui.WRAP))
        toggle.setOnClickListener {
            expanded = !expanded
            android.transition.TransitionManager.beginDelayedTransition(
                sectionColumn,
                android.transition.AutoTransition().setDuration(180),
            )
            details.visibility = if (expanded) View.VISIBLE else View.GONE
            toggle.text = sectionToggleLabel(title, expanded)
            toggle.contentDescription = toggle.text
            prefs.edit().putBoolean(stateKey, expanded).apply()
        }
        return section
    }

    private fun sectionToggleLabel(title: String, expanded: Boolean) =
        ctx.getString(if (expanded) R.string.section_show_fewer else R.string.section_show_more, title)

    private fun <T : View> T.keepVisibleWhenCollapsed(): T = apply { tag = liveOptionTag }

    private fun showSpecs(machine: Machine) {
        val hostCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val count = machine.cpuCount.coerceIn(1, hostCores)
        val cores = if (count == 1) ctx.getString(R.string.common_core_single) else ctx.getString(R.string.common_core_plural, count)
        specs.text = ctx.getString(R.string.home_specs, machine.screenSize.replace("x", " × "), cores, gb(machine.memoryMb))
    }

    private fun gb(mb: Int) = if (mb % 1024 == 0) ctx.getString(R.string.common_gb_whole, mb / 1024) else ctx.getString(R.string.common_gb_decimal, mb / 1024f)

    private fun display(machine: Machine): View {
        lateinit var row: LinearLayout
        row = Ui.row(ctx, ctx.getString(R.string.display_aspect_ratio_title), sizeLabel(machine), Ui.chevron(ctx)) {
            val shapes = AvfPlan.SHAPES
            MaterialAlertDialogBuilder(ctx)
                .setTitle(ctx.getString(R.string.display_aspect_ratio_dialog_title))
                .setSingleChoiceItems(shapes.map { shapeName(it) }.toTypedArray(), shapes.indexOf(machine.shape())) { dialog, which ->
                    if (AvfLaunch.setShape(ctx, machine, shapes[which])) actions.onScreenSizeChanged()
                    row.setSummary(sizeLabel(machine))
                    showSpecs(machine)
                    dialog.dismiss()
                }
                .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                .show()
        }.keepVisibleWhenCollapsed()
        val vsync = Ui.switchRow(ctx, ctx.getString(R.string.display_vsync_title),
            ctx.getString(R.string.display_vsync_summary),
            HwGpu.vsync(ctx)) { on -> HwGpu.setVsync(ctx, on) }.keepVisibleWhenCollapsed()
        val cool = Ui.switchRow(ctx, ctx.getString(R.string.display_cool_title),
            ctx.getString(R.string.display_cool_summary),
            prefs.getBoolean(GameSettings.KEEP_COOL, true)) { on ->
            prefs.edit().putBoolean(GameSettings.KEEP_COOL, on).apply()
            GameSettings.onChange?.invoke()
        }.keepVisibleWhenCollapsed()
        val fast = Ui.switchRow(ctx, ctx.getString(R.string.display_fast_cores_title),
            ctx.getString(R.string.display_fast_cores_summary),
            HwGpu.fastCores(ctx)) { on -> HwGpu.setFastCores(ctx, on) }.keepVisibleWhenCollapsed()
        val fastSubmit = Ui.switchRow(ctx, ctx.getString(R.string.display_fast_submit_title),
            ctx.getString(R.string.display_fast_submit_summary),
            HwGpu.fastSubmitCore(ctx)) { on -> HwGpu.setFastSubmitCore(ctx, on) }.keepVisibleWhenCollapsed()
        return Ui.section(ctx, ctx.getString(R.string.section_display), row, vsync, cool, fast, fastSubmit)
    }

    private fun sizeLabel(machine: Machine) =
        ctx.getString(R.string.display_aspect_ratio_summary, shapeName(machine.shape()), machine.screenSize.replace("x", " × "))

    private fun shapeName(aspect: String) = if (aspect == "phone") AvfPlan.nativeScreen().let { (w, h) ->
        val g = gcd(w, h)
        ctx.getString(R.string.display_shape_phone, w / g, h / g)
    } else aspect

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    /**
     * The games' Vulkan stack, top first: layers, which stack and can be reordered, over the one
     * driver that is on. The desktop stays on the phone's Vulkan driver. Changes restart games only.
     */
    private fun graphics(): View {
        val list = HwGpu.stack(ctx).toMutableList()
        fun signature() = list.filter { it.on && !HwGpu.isLiveFsr(ctx, it) }.map { it.id }
        var applied = signature()
        fun apply() {
            HwGpu.saveStack(ctx, list)
            if (signature() == applied) return
            applied = signature()
            HwGpu.restartGames()
            if (HwGpu.running) setStatus(ctx.getString(R.string.graphics_status_stack_changed, HwGpu.describe(ctx)))
        }
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        lateinit var render: () -> Unit

        fun removeEntry(e: HwGpu.Entry, layer: HwGpu.Layer?) {
            val entryName = e.displayLabel(ctx)
            MaterialAlertDialogBuilder(ctx)
                .setTitle(if (layer != null && e.builtIn) ctx.getString(R.string.graphics_dialog_use_app_title, entryName) else ctx.getString(R.string.graphics_dialog_remove_title, entryName))
                .setMessage(ctx.getString(R.string.graphics_dialog_remove_msg))
                .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                .setPositiveButton(if (layer != null && e.builtIn) ctx.getString(R.string.graphics_btn_use_app) else ctx.getString(R.string.common_remove)) { _, _ ->
                    if (layer != null) HwGpu.removeLayer(ctx, layer.library) else HwGpu.deleteDriver(ctx, e.id)
                    list.clear()
                    list += HwGpu.stack(ctx)
                    render()
                    if (layer != null) {
                        HwGpu.saveStack(ctx, list)
                        applied = signature()
                        HwGpu.restartGames()
                    } else apply()
                }
                .show()
        }

        fun row(e: HwGpu.Entry): LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(64)
            setPadding(ctx.dp(8), ctx.dp(6), ctx.dp(8), ctx.dp(6))
            setBackgroundColor(themeColor(M.attr.colorSurfaceContainer))
            val row = this
            val entryName = e.displayLabel(ctx)
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_drag)
                imageTintList = ColorStateList.valueOf(themeColor(M.attr.colorOnSurfaceVariant))
                contentDescription = ctx.getString(R.string.graphics_drag_desc, entryName)
                setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
                setOnTouchListener(dragHandle(row, box, list) { apply() })
            }, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            val layer = HwGpu.layerFor(ctx, e)
            val manifest = if (e.isLayer) LayerSettings.manifest(ctx, e) else null
            val label = if (layer != null && e.builtIn) ctx.getString(R.string.graphics_added_file_suffix, entryName) else entryName
            val summary = when {
                layer != null -> ctx.getString(
                    R.string.graphics_layer_added_sha,
                    "${layer.name} ${layer.version}".trim(),
                    layer.sha1.take(12),
                    ctx.getString(if (e.builtIn) R.string.graphics_layer_replaces_builtin else R.string.graphics_layer_from_file),
                )
                e.id == "vortek" -> ctx.getString(R.string.graphics_layer_vortek_desc)
                e.id == "bcn" -> ctx.getString(R.string.graphics_layer_bcn_desc)
                e.id == "fsr1" -> ctx.getString(R.string.graphics_layer_fsr1_desc)
                e.id == "malivk" -> ctx.getString(R.string.graphics_layer_malivk_desc)
                e.id == HwGpu.PHONE -> ctx.getString(R.string.graphics_driver_phone_desc)
                else -> ctx.getString(R.string.graphics_driver_from_file)
            }
            addView(Ui.column(ctx,
                Ui.text(ctx, M.attr.textAppearanceBodyLarge, value = label),
                Ui.text(ctx, M.attr.textAppearanceBodyMedium, M.attr.colorOnSurfaceVariant,
                    ctx.getString(if (e.isLayer) R.string.graphics_prefix_layer else R.string.graphics_prefix_driver, summary)),
            ), LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { marginStart = ctx.dp(4); marginEnd = ctx.dp(8) })
            val action = if (manifest?.settings?.any { it.view != "HIDDEN" } == true) {
                Ui.iconButton(ctx, R.drawable.ic_build, ctx.getString(R.string.graphics_configure_desc, entryName)) {
                    LayerSettingsDialog.show(
                        ctx, e, manifest, LayerSettings.values(ctx, e, manifest),
                        AvfLaunch.machine != null && !HwGpu.isLiveFsr(ctx, e),
                        onApply = { values ->
                            val changed = LayerSettings.save(ctx, e, manifest, values)
                            if (HwGpu.isLiveFsr(ctx, e)) HwGpu.writeFsrLive(ctx)
                            else if (changed && e.on) {
                                HwGpu.restartGames()
                                if (HwGpu.running) setStatus(ctx.getString(R.string.graphics_layer_settings_applied, entryName))
                            }
                        },
                        onRemove = if (layer != null) ({ removeEntry(e, layer) }) else null,
                    )
                }
            } else if (e.builtIn && layer == null) {
                View(ctx)
            } else {
                Ui.iconButton(ctx, R.drawable.ic_close, ctx.getString(R.string.graphics_remove_desc, label)) { removeEntry(e, layer) }
            }
            addView(action, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            addView(Ui.switch(ctx, e.on) { on ->
                val at = list.indexOfFirst { it.id == e.id }
                when {
                    e.isLayer -> list[at] = list[at].copy(on = on)
                    on -> list.replaceAll { if (it.isLayer) it else it.copy(on = it.id == e.id) }
                    // A driver must stay on: the phone's takes over, and stays on by itself.
                    else -> list.replaceAll { if (it.isLayer) it else it.copy(on = it.id == HwGpu.PHONE) }
                }
                post { render() }
                apply()
            }.apply { contentDescription = ctx.getString(R.string.graphics_toggle_desc, entryName) })
        }
        render = {
            box.removeAllViews()
            list.forEach { box.addView(row(it), LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP)) }
        }
        render()
        return Ui.section(ctx, ctx.getString(R.string.section_graphics),
            openGlBackend(),
            Ui.text(ctx, M.attr.textAppearanceBodySmall, M.attr.colorOnSurfaceVariant,
                ctx.getString(R.string.graphics_layers_intro)).apply {
                setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(8))
            },
            box,
            Ui.row(ctx, ctx.getString(R.string.graphics_add_layer_or_driver_title), ctx.getString(R.string.graphics_add_layer_or_driver_desc), Ui.chevron(ctx)) {
                actions.importDriver()
            },
            direct3d(),
            Ui.row(ctx, ctx.getString(R.string.graphics_add_dxvk_title), ctx.getString(R.string.graphics_add_dxvk_desc), Ui.chevron(ctx)) {
                actions.importDxvk()
            },
            shaderCacheRow(),
            Ui.text(ctx, M.attr.textAppearanceBodySmall, M.attr.colorOnSurfaceVariant,
                ctx.getString(R.string.graphics_layers_footer)).apply {
                setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(12))
            })
    }

    /** OpenGL renderer choice applies to game channels only; changing it replaces :games, not DWM. */
    private fun openGlBackend(): View {
        val selected = HwGpu.openGlBackend(ctx)
        val picker = Ui.segmented(
            ctx,
            listOf("Zink", "Gladio"),
            if (selected == HwGpu.OPENGL_GLADIO) 1 else 0,
        ) { choice ->
            val backend = if (choice == 1) HwGpu.OPENGL_GLADIO else HwGpu.OPENGL_ZINK
            if (backend == HwGpu.openGlBackend(ctx)) return@segmented
            HwGpu.setOpenGlBackend(ctx, backend)
            if (HwGpu.running) {
                val backendDesc = ctx.getString(if (backend == HwGpu.OPENGL_GLADIO) R.string.graphics_opengl_gladio_desc else R.string.graphics_opengl_zink_desc)
                setStatus(ctx.getString(R.string.graphics_opengl_status, backendDesc))
            }
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = ctx.dp(64)
            setPadding(ctx.dp(20), ctx.dp(10), ctx.dp(16), ctx.dp(10))
            addView(Ui.text(ctx, M.attr.textAppearanceBodyLarge, value = ctx.getString(R.string.graphics_opengl_title)))
            addView(Ui.text(ctx, M.attr.textAppearanceBodyMedium, M.attr.colorOnSurfaceVariant,
                ctx.getString(R.string.graphics_opengl_desc)))
            addView(picker, LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP).apply { topMargin = ctx.dp(10) })
        }
    }

    private var direct3dBox: LinearLayout? = null

    /** Which DXVK draws Direct3D: exactly one on. Switching restarts the renderer, like a driver swap. */
    private fun direct3d(): View {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        direct3dBox = box
        fillDirect3d()
        return box
    }

    fun refreshGraphics() = fillDirect3d()

    private fun fillDirect3d() {
        val box = direct3dBox ?: return
        box.removeAllViews()
        // Desktop always stays on the built-in DXVK-Sarek (shown, not changeable).
        box.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(64)
            setPadding(ctx.dp(20), ctx.dp(6), ctx.dp(20), ctx.dp(6))
            setBackgroundColor(themeColor(M.attr.colorSurfaceContainer))
            addView(Ui.column(ctx,
                Ui.text(ctx, M.attr.textAppearanceBodyLarge, value = ctx.getString(R.string.graphics_desktop_dxvk, HwGpu.DXVK_SHIPPED_NAME)),
                Ui.text(ctx, M.attr.textAppearanceBodyMedium, M.attr.colorOnSurfaceVariant,
                    ctx.getString(R.string.graphics_desktop_dxvk_desc)),
            ), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        }, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        val choice = HwGpu.dxvkChoice(ctx)
        for (d in HwGpu.dxvkList(ctx)) {
            box.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(64)
                setPadding(ctx.dp(20), ctx.dp(6), ctx.dp(8), ctx.dp(6))
                setBackgroundColor(themeColor(M.attr.colorSurfaceContainer))
                addView(Ui.column(ctx,
                    Ui.text(ctx, M.attr.textAppearanceBodyLarge, value = ctx.getString(R.string.graphics_games_dxvk, d.name)),
                    Ui.text(ctx, M.attr.textAppearanceBodyMedium, M.attr.colorOnSurfaceVariant,
                        ctx.getString(if (d.builtIn) R.string.graphics_games_dxvk_builtin else R.string.graphics_games_dxvk_custom)),
                ), LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { marginEnd = ctx.dp(8) })
                addView(Ui.switch(ctx, d.id == choice) { on ->
                    if (on && d.id != choice) {
                        HwGpu.useDxvk(ctx, d.id)
                        HwGpu.restartGames()
                        if (HwGpu.running) setStatus(ctx.getString(R.string.graphics_games_dxvk_status, d.name, HwGpu.DXVK_SHIPPED_NAME))
                    }
                    post { fillDirect3d() }
                }.apply { contentDescription = ctx.getString(R.string.graphics_games_dxvk_toggle_desc, d.name) })
                if (d.builtIn) addView(View(ctx), LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
                else addView(Ui.iconButton(ctx, R.drawable.ic_close, ctx.getString(R.string.graphics_remove_desc, d.name)) {
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(ctx.getString(R.string.graphics_dialog_remove_title, d.name))
                        .setMessage(ctx.getString(R.string.graphics_dialog_remove_msg))
                        .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                        .setPositiveButton(ctx.getString(R.string.common_remove)) { _, _ ->
                            val was = d.id == choice
                            HwGpu.deleteDxvk(ctx, d.id)
                            if (was) HwGpu.restartGames()
                            fillDirect3d()
                        }
                        .show()
                }, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            }, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        }
    }

    /** Compiled shader caches, listed by game and deletable individually when Windows is off. */
    private fun shaderCacheRow(): View {
        fun summary() = HwGpu.shaderCacheSummary(ctx) ?: ctx.getString(R.string.shader_cache_empty)
        lateinit var row: LinearLayout
        val manage = Ui.button(ctx, ctx.getString(R.string.shader_cache_manage), M.attr.borderlessButtonStyle) { showShaderCacheDialog(row) }
        row = Ui.row(ctx, ctx.getString(R.string.shader_cache_title), summary(), manage)
        return row
    }

    private fun showShaderCacheDialog(summaryRow: LinearLayout) {
        val entries = HwGpu.shaderCacheEntries(ctx)
        val windowsRunning = AvfLaunch.machine != null
        var managerDialog: androidx.appcompat.app.AlertDialog? = null
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(4))
        }
        content.addView(Ui.text(
            ctx, M.attr.textAppearanceBodyMedium, M.attr.colorOnSurfaceVariant,
            ctx.getString(if (windowsRunning) R.string.shader_cache_warning_running else R.string.shader_cache_info)
        ).apply { setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(12)) })

        if (entries.isEmpty()) {
            content.addView(Ui.text(ctx, M.attr.textAppearanceBodyMedium, M.attr.colorOnSurfaceVariant,
                ctx.getString(R.string.shader_cache_none)).apply {
                setPadding(ctx.dp(16), ctx.dp(18), ctx.dp(16), ctx.dp(18))
            })
        } else entries.forEachIndexed { index, entry ->
            val item = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(4), ctx.dp(8))
                minimumHeight = ctx.dp(68)
            }
            val icon = ImageView(ctx).apply {
                setImageResource(if (entry.shared) R.drawable.ic_folder else R.drawable.ic_gamepad)
                imageTintList = ColorStateList.valueOf(themeColor(M.attr.colorOnSurfaceVariant))
                contentDescription = null
            }
            val entryName = if (entry.shared) ctx.getString(R.string.shader_cache_shared_name) else entry.name
            item.addView(icon, LinearLayout.LayoutParams(ctx.dp(32), ctx.dp(32)).apply { marginEnd = ctx.dp(12) })
            val labels = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(Ui.text(ctx, M.attr.textAppearanceBodyLarge, value = entryName))
            labels.addView(Ui.text(ctx, M.attr.textAppearanceBodySmall, M.attr.colorOnSurfaceVariant,
                ctx.getString(if (entry.shared) R.string.shader_cache_shared_desc else R.string.shader_cache_game_desc)))
            item.addView(labels, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            item.addView(Ui.text(ctx, M.attr.textAppearanceLabelMedium, value = cacheSizeLabel(entry.bytes)).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(8), 0, ctx.dp(4), 0)
            })
            val delete = Ui.iconButton(ctx, R.drawable.ic_delete, ctx.getString(R.string.shader_cache_delete_desc, entryName)) {
                if (windowsRunning) return@iconButton
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(ctx.getString(R.string.shader_cache_delete_one_title, entryName))
                    .setMessage(ctx.getString(R.string.shader_cache_delete_one_msg))
                    .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                    .setPositiveButton(ctx.getString(R.string.common_delete)) { _, _ ->
                        HwGpu.deleteShaderCache(ctx, entry.id)
                        summaryRow.setSummary(HwGpu.shaderCacheSummary(ctx) ?: ctx.getString(R.string.shader_cache_empty))
                        managerDialog?.dismiss()
                        showShaderCacheDialog(summaryRow)
                    }
                    .show()
            }.apply { isEnabled = !windowsRunning }
            item.addView(delete, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            content.addView(item, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
            if (index != entries.lastIndex) {
                content.addView(View(ctx).apply { setBackgroundColor(themeColor(M.attr.colorOutlineVariant)) },
                    LinearLayout.LayoutParams(Ui.MATCH, ctx.dp(1)))
            }
        }

        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            addView(content, android.widget.FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP))
        }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(ctx.getString(R.string.shader_cache_dialog_title))
            .setView(scroll)
            .setNegativeButton(ctx.getString(R.string.common_close), null)
            .apply { if (entries.isNotEmpty() && !windowsRunning) setPositiveButton(ctx.getString(R.string.shader_cache_delete_all), null) }
            .create()
        dialog.setOnShowListener {
            if (entries.isNotEmpty() && !windowsRunning) {
                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(ctx.getString(R.string.shader_cache_delete_all_title))
                        .setMessage(ctx.getString(R.string.shader_cache_delete_all_msg))
                        .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                        .setPositiveButton(ctx.getString(R.string.shader_cache_delete_all)) { _, _ ->
                            HwGpu.clearShaderCache(ctx)
                            summaryRow.setSummary(ctx.getString(R.string.shader_cache_empty))
                            dialog.dismiss()
                            showShaderCacheDialog(summaryRow)
                        }
                        .show()
                }
            }
        }
        managerDialog = dialog
        dialog.show()
    }

    private fun cacheSizeLabel(bytes: Long): String = when {
        bytes < (1L shl 20) -> ctx.getString(R.string.size_under_1mb)
        else -> ctx.getString(R.string.size_mb, (bytes / (1L shl 20)).toInt())
    }

    /**
     * Drag by the handle: the row follows the finger and trades places with a neighbour once past
     * its middle. Layers only trade with layers and drivers with drivers, since layers always run on top.
     */
    private fun dragHandle(row: View, box: LinearLayout, list: MutableList<HwGpu.Entry>, done: () -> Unit): View.OnTouchListener {
        var lastY = 0f
        return View.OnTouchListener { handle, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    handle.parent.requestDisallowInterceptTouchEvent(true)
                    row.elevation = ctx.dp(6).toFloat()
                    lastY = ev.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    row.translationY += ev.rawY - lastY
                    lastY = ev.rawY
                    val at = box.indexOfChild(row)
                    val next = box.getChildAt(at + 1)
                    val prev = box.getChildAt(at - 1)
                    fun same(i: Int) = i in list.indices && list[i].isLayer == list[at].isLayer
                    if (next != null && same(at + 1) && row.translationY > next.height / 2f) {
                        java.util.Collections.swap(list, at, at + 1)
                        box.removeView(next)
                        box.addView(next, at)
                        row.translationY -= next.height
                    } else if (prev != null && same(at - 1) && row.translationY < -prev.height / 2f) {
                        java.util.Collections.swap(list, at, at - 1)
                        box.removeView(prev)
                        box.addView(prev, at)
                        row.translationY += prev.height
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    row.animate().translationY(0f).withEndAction { row.elevation = 0f }.start()
                    done()
                }
            }
            true
        }
    }

    private fun input() = Ui.section(ctx, ctx.getString(R.string.section_input),
        Ui.switchRow(ctx, ctx.getString(R.string.input_trackpad_title),
            ctx.getString(R.string.input_trackpad_desc),
            prefs.getBoolean(MainActivity.TRACKPAD, false)) { on ->
            prefs.edit().putBoolean(MainActivity.TRACKPAD, on).apply()
            VsockInput.touchMode = if (on) VsockInput.TouchMode.TRACKPAD else VsockInput.TouchMode.TOUCH
        }.keepVisibleWhenCollapsed(),
        Ui.switchRow(ctx, ctx.getString(R.string.input_rumble_title), ctx.getString(R.string.input_rumble_desc),
            prefs.getBoolean(GamepadInput.RUMBLE, true)) { on ->
            prefs.edit().putBoolean(GamepadInput.RUMBLE, on).apply()
            if (!on) GamepadInput.stopAllRumble()
        }.keepVisibleWhenCollapsed(),
        Ui.row(ctx, ctx.getString(R.string.input_phone_rumble_title),
            ctx.getString(R.string.input_phone_rumble_desc)).keepVisibleWhenCollapsed(),
        Ui.segmented(ctx, listOf(ctx.getString(R.string.input_rumble_auto), ctx.getString(R.string.input_rumble_phone), ctx.getString(R.string.input_rumble_controller)),
            GamepadInput.PHONE_RUMBLE_MODES.indexOf(prefs.getString(GamepadInput.PHONE_RUMBLE, "auto")).coerceAtLeast(0)) { i ->
            prefs.edit().putString(GamepadInput.PHONE_RUMBLE, GamepadInput.PHONE_RUMBLE_MODES[i]).apply()
        }.keepVisibleWhenCollapsed(),
        Ui.row(ctx, ctx.getString(R.string.input_player1_title),
            ctx.getString(R.string.input_player1_desc)).keepVisibleWhenCollapsed(),
        Ui.segmented(ctx, listOf("Xbox", "DualShock 4"),
            if (prefs.getString(GamepadInput.PLAYER1, "xbox") == "ds4") 1 else 0) { i ->
            prefs.edit().putString(GamepadInput.PLAYER1, if (i == 1) "ds4" else "xbox").apply()
            GamepadInput.player1Changed()
        }.keepVisibleWhenCollapsed(),
        Ui.row(ctx, ctx.getString(R.string.input_mouse_speed_title), ctx.getString(R.string.input_mouse_speed_desc)).keepVisibleWhenCollapsed(),
        Ui.slider(ctx, 0.25f, 4f, 0.25f, prefs.getFloat(MainActivity.GAME_SPEED, 1f), { "%.2fx".format(it) }) { v ->
            prefs.edit().putFloat(MainActivity.GAME_SPEED, v).apply()
            VsockInput.gameSpeed = v
        }.keepVisibleWhenCollapsed())

    private fun network(machine: Machine) = Ui.section(ctx, ctx.getString(R.string.section_network),
        Ui.switchRow(ctx, ctx.getString(R.string.network_lan_title),
            ctx.getString(R.string.network_lan_desc),
            machine.lanMode) { on ->
            machine.lanMode = on
            machine.save()
            GuestAgent.setLanMode(on)
        }.keepVisibleWhenCollapsed())

    /**
     * Debloat toggles: things a gaming VM does not need. Applied at first boot by hwmanager,
     * which reads C:\HyperWin\debloat.cfg written during machine prep. Changes here are saved
     * to the machine and take effect the next time Windows is installed from an ISO.
     */
    private fun debloat(machine: Machine): View {
        fun db(label: String, summary: String, get: () -> Boolean, set: (Boolean) -> Unit) =
            Ui.switchRow(ctx, label, summary, get()) { on -> set(on); machine.save() }
        return Ui.section(ctx, ctx.getString(R.string.section_debloat),
            Ui.text(ctx, M.attr.textAppearanceBodySmall, M.attr.colorOnSurfaceVariant,
                ctx.getString(R.string.debloat_intro)).apply {
                setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(8))
            },
            db(ctx.getString(R.string.debloat_defender_title),
                ctx.getString(R.string.debloat_defender_desc),
                { machine.dbDefender }) { machine.dbDefender = it },
            db(ctx.getString(R.string.debloat_updates_title),
                ctx.getString(R.string.debloat_updates_desc),
                { machine.dbUpdates }) { machine.dbUpdates = it },
            db(ctx.getString(R.string.debloat_onedrive_title),
                ctx.getString(R.string.debloat_onedrive_desc),
                { machine.dbOneDrive }) { machine.dbOneDrive = it },
            db(ctx.getString(R.string.debloat_telemetry_title),
                ctx.getString(R.string.debloat_telemetry_desc),
                { machine.dbTelemetry }) { machine.dbTelemetry = it },
            db(ctx.getString(R.string.debloat_cortana_title),
                ctx.getString(R.string.debloat_cortana_desc),
                { machine.dbCortana }) { machine.dbCortana = it },
            db(ctx.getString(R.string.debloat_superfetch_title),
                ctx.getString(R.string.debloat_superfetch_desc),
                { machine.dbSuperfetch }) { machine.dbSuperfetch = it },
            db(ctx.getString(R.string.debloat_search_title),
                ctx.getString(R.string.debloat_search_desc),
                { machine.dbSearch }) { machine.dbSearch = it },
            db(ctx.getString(R.string.debloat_background_title),
                ctx.getString(R.string.debloat_background_desc),
                { machine.dbBackground }) { machine.dbBackground = it },
            db(ctx.getString(R.string.debloat_gamebar_title),
                ctx.getString(R.string.debloat_gamebar_desc),
                { machine.dbGameBar }) { machine.dbGameBar = it },
            db(ctx.getString(R.string.debloat_tips_title),
                ctx.getString(R.string.debloat_tips_desc),
                { machine.dbTips }) { machine.dbTips = it },
        )
    }

    private fun files() = Ui.section(ctx, ctx.getString(R.string.section_files),
        Ui.switchRow(ctx, ctx.getString(R.string.files_share_title),
            ctx.getString(if (FileShare.permitted()) R.string.files_share_desc_permitted else R.string.files_share_desc_unpermitted),
            FileShare.enabled(ctx) && FileShare.permitted()) { on ->
            prefs.edit().putBoolean(FileShare.PREF, on).apply()
            if (on && !FileShare.permitted()) FileShare.askPermission(ctx)
            FileShare.publish(ctx)
        }.keepVisibleWhenCollapsed(),
        Ui.row(ctx, ctx.getString(R.string.files_fast_drive_title),
            ctx.getString(R.string.files_fast_drive_desc)))

    private fun coreLabel(count: Int, hostCores: Int): String = when {
        count <= 1 -> ctx.getString(R.string.common_core_single)
        count >= hostCores -> ctx.getString(R.string.common_core_all, hostCores)
        hostCores >= 4 && count == hostCores / 2 -> ctx.getString(R.string.common_core_half, count)
        else -> ctx.getString(R.string.common_core_plural, count)
    }

    private fun performance(machine: Machine): View {
        val hostCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val clampedCores = machine.cpuCount.coerceIn(1, hostCores)
        val coreValue = Ui.text(ctx, M.attr.textAppearanceBodyLarge, M.attr.colorPrimary, coreLabel(clampedCores, hostCores))
        val coreSlider = Ui.slider(ctx, 1f, maxOf(2, hostCores).toFloat(), 1f, clampedCores.toFloat(), { coreLabel(it.toInt(), hostCores) }) {
            machine.cpuCount = it.toInt().coerceIn(1, hostCores)
            machine.save()
            coreValue.text = coreLabel(machine.cpuCount, hostCores)
            showSpecs(machine)
        }.apply {
            contentDescription = ctx.getString(R.string.perf_cores_slider_desc)
            isEnabled = hostCores > 1
        }
        val cores = Ui.column(ctx,
            Ui.row(ctx, ctx.getString(R.string.perf_cores_title), "", coreValue).apply { minimumHeight = ctx.dp(40) },
            coreSlider.apply { setPadding(ctx.dp(12), 0, ctx.dp(12), ctx.dp(4)) },
        )
        val value = Ui.text(ctx, M.attr.textAppearanceBodyLarge, M.attr.colorPrimary, gb(machine.memoryMb))
        val slider = Ui.slider(ctx, Machine.MIN_MEMORY_MB.toFloat(), maxMemoryMb(ctx).toFloat(), 512f, machine.memoryMb.toFloat(), { gb(it.toInt()) }) {
            machine.memoryMb = it.toInt()
            machine.save()
            value.text = gb(machine.memoryMb)
            showSpecs(machine)
        }.apply { contentDescription = ctx.getString(R.string.perf_memory_slider_desc) }
        val memory = Ui.column(ctx,
            Ui.row(ctx, ctx.getString(R.string.perf_memory_title), "", value).apply { minimumHeight = ctx.dp(40) },
            slider.apply { setPadding(ctx.dp(12), 0, ctx.dp(12), ctx.dp(8)) },
        )
        // The disk only grows: shrinking would cut off Windows' files.
        val diskNow = (machine.disk.length() shr 30).toInt()
        val diskMax = diskNow + ((machine.dir.usableSpace shr 30).toInt() - 4).coerceAtLeast(0) / 8 * 8
        val diskValue = Ui.text(ctx, M.attr.textAppearanceBodyLarge, M.attr.colorPrimary, ctx.getString(R.string.common_gb_whole, machine.diskSizeGb))
        val disk = Ui.column(ctx,
            Ui.row(ctx, ctx.getString(R.string.perf_disk_title), ctx.getString(R.string.perf_disk_summary), diskValue).apply { minimumHeight = ctx.dp(40) },
        )
        if (diskNow > 0 && diskMax > diskNow) disk.addView(
            Ui.slider(ctx, diskNow.toFloat(), diskMax.toFloat(), 8f,
                machine.diskSizeGb.coerceIn(diskNow, diskMax).let { diskNow + (it - diskNow) / 8 * 8 }.toFloat(), { ctx.getString(R.string.common_gb_whole, it.toInt()) }) {
                machine.diskSizeGb = it.toInt()
                machine.save()
                diskValue.text = ctx.getString(R.string.common_gb_whole, machine.diskSizeGb)
            }.apply { contentDescription = ctx.getString(R.string.perf_disk_slider_desc); setPadding(ctx.dp(12), 0, ctx.dp(12), ctx.dp(8)) })
        val cpuStatus = Ui.text(ctx, M.attr.textAppearanceBodySmall, M.attr.colorOnSurfaceVariant,
            if (ExperimentalCpuPerformance.enabled(ctx) && !GuestAgent.connected) ctx.getString(R.string.cpu_perf_status_will_apply)
            else ExperimentalCpuPerformance.statusText(ctx)).apply {
            tag = liveOptionTag
        }
        val listener: (Int) -> Unit = { resId ->
            cpuStatus.text = if (ExperimentalCpuPerformance.enabled(ctx) && !GuestAgent.connected) ctx.getString(R.string.cpu_perf_status_will_apply) else ctx.getString(resId)
        }
        cpuStatus.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { ExperimentalCpuPerformance.listen(listener) }
            override fun onViewDetachedFromWindow(v: View) { ExperimentalCpuPerformance.unlisten(listener) }
        })
        val experimental = Ui.switchRow(ctx, ctx.getString(R.string.perf_experimental_cpu_title),
            ctx.getString(R.string.perf_experimental_cpu_desc),
            ExperimentalCpuPerformance.enabled(ctx)) { on -> ExperimentalCpuPerformance.setEnabled(ctx, on) }.keepVisibleWhenCollapsed()
        experimental.gravity = Gravity.TOP
        (experimental.getChildAt(1).layoutParams as LinearLayout.LayoutParams).topMargin = ctx.dp(2)
        cpuStatus.setPadding(ctx.dp(20), 0, ctx.dp(20), ctx.dp(12))
        return Ui.section(ctx, ctx.getString(R.string.section_performance), cores, memory, disk, experimental, cpuStatus)
    }

    private fun startup() = Ui.section(ctx, ctx.getString(R.string.section_startup),
        Ui.row(ctx, ctx.getString(R.string.startup_open_to_title), "", Ui.segmented(ctx, listOf(ctx.getString(R.string.common_settings), ctx.getString(R.string.common_windows)),
            if (prefs.getBoolean(MainActivity.BOOT_ON_LAUNCH, false)) 1 else 0) {
            prefs.edit().putBoolean(MainActivity.BOOT_ON_LAUNCH, it == 1).apply()
        }))

    private fun language(): View {
        val localeManager = ctx.getSystemService(LocaleManager::class.java)
        val tags = listOf("", "en", "tr")
        val names = listOf(
            ctx.getString(R.string.language_system_default),
            ctx.getString(R.string.language_english),
            ctx.getString(R.string.language_turkish),
        )
        fun currentIndex(): Int {
            val active = localeManager.applicationLocales.takeIf { !it.isEmpty }?.get(0)?.language ?: ""
            return tags.indexOf(active).coerceAtLeast(0)
        }
        return Ui.section(ctx, ctx.getString(R.string.section_language),
            Ui.row(ctx, ctx.getString(R.string.language_app_title), names[currentIndex()], Ui.chevron(ctx)) {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(ctx.getString(R.string.language_dialog_title))
                    .setSingleChoiceItems(names.toTypedArray(), currentIndex()) { dialog, which ->
                        val tag = tags[which]
                        localeManager.applicationLocales = if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
                        dialog.dismiss()
                    }
                    .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                    .show()
            })
    }

    private fun advanced(running: Boolean, machine: Machine): View {
        val rows = mutableListOf<View>(
            Ui.row(ctx, ctx.getString(R.string.logs_title), ctx.getString(R.string.advanced_logs_desc), Ui.chevron(ctx)) { actions.showLogs() }
                .keepVisibleWhenCollapsed(),
            Ui.switchRow(ctx, ctx.getString(R.string.advanced_update_drivers_title),
                ctx.getString(R.string.advanced_update_drivers_desc),
                prefs.getBoolean(GuestAgent.PREF_UPDATES, true)) { on ->
                prefs.edit().putBoolean(GuestAgent.PREF_UPDATES, on).apply()
                GuestAgent.applyManagerSettings(ctx)
            },
            Ui.switchRow(ctx, ctx.getString(R.string.advanced_adjust_aspect_title),
                ctx.getString(R.string.advanced_adjust_aspect_desc),
                prefs.getBoolean(GuestAgent.PREF_SCREEN, true)) { on ->
                prefs.edit().putBoolean(GuestAgent.PREF_SCREEN, on).apply()
                GuestAgent.applyManagerSettings(ctx)
            },
        )
        if (running) {
            rows += Ui.row(ctx, ctx.getString(R.string.advanced_force_stop_title), ctx.getString(R.string.advanced_force_stop_desc), Ui.chevron(ctx)) {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(ctx.getString(R.string.advanced_force_stop_dialog_title))
                    .setMessage(ctx.getString(R.string.advanced_force_stop_dialog_msg))
                    .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                    .setPositiveButton(ctx.getString(R.string.dialog_force_stop_btn)) { _, _ -> actions.forceStop() }
                    .show()
            }.keepVisibleWhenCollapsed()
        } else {
            rows += Ui.row(
                ctx,
                ctx.getString(R.string.advanced_repair_drivers_title),
                ctx.getString(R.string.advanced_repair_drivers_desc),
                Ui.chevron(ctx),
            ) { actions.updateGuestDrivers() }
            rows += Ui.row(ctx, ctx.getString(R.string.advanced_reinstall_title), ctx.getString(R.string.advanced_reinstall_desc), Ui.chevron(ctx)) {
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(ctx.getString(R.string.advanced_reinstall_dialog_title))
                    .setMessage(ctx.getString(R.string.advanced_reinstall_dialog_msg))
                    .setNegativeButton(ctx.getString(R.string.common_cancel), null)
                    .setPositiveButton(ctx.getString(R.string.common_continue)) { _, _ -> actions.reinstall() }
                    .show()
            }
        }
        if (Updater.enabled(ctx)) {
            val skipped = Updater.declined(ctx)
            val current = Updater.current(ctx)
            val summary = if (skipped == null) ctx.getString(R.string.advanced_update_summary, current)
            else ctx.getString(R.string.advanced_update_summary_skipped, current, skipped)
            rows += Ui.row(ctx, ctx.getString(R.string.advanced_check_updates_title), summary, Ui.chevron(ctx)) {
                (ctx as? android.app.Activity)?.let { Updater.check(it, manual = true) }
            }
        }
        return Ui.section(ctx, ctx.getString(R.string.section_advanced), *rows.toTypedArray())
    }

    /** The projects whose code ships in the app, each with its own license text (assets/licenses). */
    private fun about() = Ui.section(ctx, ctx.getString(R.string.section_about),
        Ui.row(ctx, ctx.getString(R.string.about_licenses_title), ctx.getString(R.string.about_licenses_desc), Ui.chevron(ctx)) {
            // index.txt: file|name|what it does here|license
            val entries = ctx.assets.open("licenses/index.txt").bufferedReader().readLines().map { it.split('|') }.filter { it.size == 4 }
            MaterialAlertDialogBuilder(ctx)
                .setTitle(ctx.getString(R.string.about_licenses_title))
                .setItems(entries.map { "${it[1]}\n${it[2]} · ${it[3]}" }.toTypedArray()) { _, i ->
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(entries[i][1])
                        .setMessage(ctx.assets.open("licenses/${entries[i][0]}").bufferedReader().readText())
                        .setPositiveButton(ctx.getString(R.string.common_close), null)
                        .show()
                }
                .setPositiveButton(ctx.getString(R.string.common_close), null)
                .show()
        })

    companion object {
        /** Most memory a machine may ask for: two thirds of the phone's, in 512 MB steps. */
        fun maxMemoryMb(ctx: Context): Int {
            val info = ActivityManager.MemoryInfo()
            (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            val twoThirds = (info.totalMem / (1024 * 1024) * 2 / 3).toInt() / 512 * 512
            return maxOf(twoThirds, Machine.MIN_MEMORY_MB)
        }
    }
}
