package com.iqscanner.link

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the settings screen reads and changes (MainActivity does it, on the phone or through the PC). */
interface SettingsHost {
    val linked: Boolean
    val pcName: String
    /** The scanner's settings as last read (null: no scanner), handed over on the UI thread. */
    fun readControls(done: (List<ControlItem>?) -> Unit)
    fun setControl(key: String, value: Int?, auto: Boolean?)
    fun resetControl(key: String)
    fun lockNow()
    fun unlockAuto()
    /** 'Lock now' or 'Automatic' is running. */
    val locking: Boolean
    fun options(): ScanOptions
    fun setOption(name: String, value: Any)
    fun closeSettings()
    /** The 16:9 heights the scanner offers (empty: none known), and the largest one allowed. */
    val lines: List<Int>
    val maxLines: Int
    fun setMaxLines(v: Int)
    /** The mode running now ("1920 × 1080 · 30 fps"; "" with no scanner). */
    val running: String
    /** Why it runs below the chosen resolution ("" when it does not). */
    val resolutionNote: String
}

class ScanOptions(val guided: Boolean, val overlap: Double, val grid: Boolean, val closer: Boolean,
                  val sounds: Boolean, val soundRoute: String, val liveToPc: Boolean, val refine: Boolean,
                  val moving: Boolean = true)

/**
 * The phone's own settings screen (1.1.9): the scanner's settings as on the PC (Lock now,
 * Automatic, each setting with its range, exposure on a log scale, Low-light boost) and the
 * scan options, so a scan works fully with no PC at hand.  While linked, every change goes
 * through the PC (it keeps the settings, and both stay the same).  Built in code, in the
 * Midnight look of the panel.
 */
class SettingsScreen(private val ctx: Context, private val host: SettingsHost) {
    val view: FrameLayout
    private val controlsBox: LinearLayout
    private val lockText: TextView
    private val lockSpin: ProgressBar
    private val btnLock: Button
    private val btnAuto: Button
    private val optionsBox: LinearLayout
    private val linkNote: TextView
    private val resBox: LinearLayout
    private var resSig = ""
    private val rows = LinkedHashMap<String, Row>()
    private var keys = ""

    private class Row(val item: ControlItem, val root: View) {
        var value: TextView? = null
        var seek: SeekBar? = null
        var auto: Switch? = null
        var choice: Switch? = null
        var chips: List<Pair<Int, TextView>> = emptyList()
        var tip: TextView? = null
        var touchedMs = 0L                       // the user moved it: not overwritten by reads for a moment
        var dragging = false
        var lastSendMs = 0L
    }

    init {
        view = FrameLayout(ctx).apply {
            setBackgroundColor(Color.argb(244, 10, 14, 22))
            isClickable = true
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        // head: icon, title, Done
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_settings)
            imageTintList = ColorStateList.valueOf(color(R.color.accent2))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        head.addView(text("Settings", 16f, R.color.text, medium = true).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also { lp ->
                lp.marginStart = dp(10)
            }
        })
        head.addView(Button(ctx, null, 0, R.style.Btn_Primary).apply {
            text = "Done"
            setOnClickListener { host.closeSettings() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
        })
        col.addView(head)
        // two columns side by side on a wide screen (the phone lies sideways), else one
        val wide = ctx.resources.configuration.screenWidthDp >= 600
        val cols = LinearLayout(ctx).apply { orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val right = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        cols.addView(left, if (wide) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
        else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        cols.addView(right, (if (wide) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)).also {
            if (wide) it.marginStart = dp(12)
        })
        col.addView(ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(cols)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).also {
                it.topMargin = dp(6)
            }
        })
        view.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))

        // ---- SCANNER: lock, then each setting
        val scanner = card(left, "SCANNER", R.drawable.ic_sensors_s)
        val lock = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = round(Color.argb(28, 47, 123, 255), Color.argb(100, 47, 123, 255), 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val lockHead = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lockHead.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_shield)
            imageTintList = ColorStateList.valueOf(color(R.color.accent2))
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        lockHead.addView(text("Lock the automatic values", 13f, R.color.text, medium = true).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also { lp ->
                lp.marginStart = dp(8)
            }
        })
        lockSpin = ProgressBar(ctx).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(color(R.color.accent2))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).also { it.marginEnd = dp(8) }
            visibility = View.GONE
        }
        lockHead.addView(lockSpin)
        btnAuto = Button(ctx, null, 0, R.style.Btn).apply {
            text = "Automatic"
            setOnClickListener { host.unlockAuto(); refreshLock(true) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).also {
                it.marginEnd = dp(6)
            }
        }
        btnLock = Button(ctx, null, 0, R.style.Btn_Primary).apply {
            text = "Lock now"
            setOnClickListener { host.lockNow(); refreshLock(true) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
        }
        lockHead.addView(btnAuto)
        lockHead.addView(btnLock)
        lock.addView(lockHead)
        lockText = text("", 11.5f, R.color.muted).also { it.setPadding(0, dp(4), 0, 0) }
        lock.addView(lockText)
        scanner.addView(lock)
        resBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scanner.addView(resBox)
        controlsBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scanner.addView(controlsBox)

        // ---- SCAN options, sounds, cloud
        optionsBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val scan = card(right, "SCAN", R.drawable.ic_scan_s)
        linkNote = text("", 11.5f, R.color.faint).also { it.setPadding(0, 0, 0, dp(4)) }
        scan.addView(linkNote)
        scan.addView(optionsBox)
        buildOptions()
    }

    // ================================================================ updates
    /** The scanner's settings read again (every second while open). */
    fun update(list: List<ControlItem>?) {
        refreshLock(false)
        buildResolution()
        val items = (list ?: emptyList()).filter { it.key in LABELS && (it.options != null || it.max > it.min || it.autoSupported) }
        val sig = items.joinToString(",") { it.key + ":" + it.min + ":" + it.max }
        if (sig != keys) {
            keys = sig
            buildControls(items, list == null)
            return
        }
        val now = SystemClock.uptimeMillis()
        for (it in items) {
            val r = rows[it.key] ?: continue
            if (r.dragging || now - r.touchedMs < 2500) continue
            r.item.value = it.value
            r.item.auto = it.auto
            show(r)
        }
    }

    /** The scan options again (a change from the PC, or the link came or went). */
    fun refreshOptions() = buildOptions()

    private fun refreshLock(pressed: Boolean) {
        val busy = pressed || host.locking
        lockSpin.visibility = if (busy) View.VISIBLE else View.GONE
        btnLock.isEnabled = !busy && rows.isNotEmpty()
        val fixed = rows.values.filter { it.item.autoSupported && !it.item.auto && it.item.key in LOCK_KEYS }
        btnAuto.visibility = if (fixed.isNotEmpty() && !busy) View.VISIBLE else View.GONE
        lockText.text = when {
            busy -> "Locking…  hold the scanner still on what you scan"
            rows.isEmpty() -> "Plug in the scanner to change its settings."
            fixed.isNotEmpty() -> "Fixed now: " + fixed.joinToString(", ") { LABELS[it.item.key]!!.lowercase() } +
                ". Automatic lets them adjust by themselves again."
            else -> "Aim at what you scan, wait a second, then lock: light intake, colour temperature and working distance stay " +
                "as they are now for the whole scan."
        }
    }

    // ================================================================ scanner settings
    /** The scanner's resolution: the 16:9 modes it offers, up to 4K, and the one running now. */
    private fun buildResolution() {
        val lines = host.lines
        val chosen = lines.filter { it <= host.maxLines }.maxOrNull() ?: lines.minOrNull() ?: 0
        val running = host.running
        val note = host.resolutionNote
        val sig = lines.joinToString(",") + "/" + chosen + "/" + running + "/" + note
        if (sig == resSig) return
        resSig = sig
        resBox.removeAllViews()
        if (lines.size >= 2) {
            val head = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            head.addView(text("Resolution", 13f, R.color.text, medium = true).also {
                it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            for (l in lines) {
                val t = text(Pick.label(l), 12f, R.color.text, medium = true).also {
                    it.gravity = Gravity.CENTER
                    it.setPadding(dp(10), dp(5), dp(10), dp(5))
                    val sel = l == chosen
                    it.background = if (sel) round(color(R.color.accent), color(R.color.accent2), 9)
                    else round(color(R.color.card), color(R.color.border), 9)
                    it.setTextColor(if (sel) Color.WHITE else color(R.color.muted))
                    it.setOnClickListener { host.setMaxLines(l) }
                }
                head.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginStart = dp(4) })
            }
            resBox.addView(head)
        } else if (running.isNotEmpty()) {
            resBox.addView(text("Resolution", 13f, R.color.text, medium = true).also { it.setPadding(0, dp(10), 0, 0) })
        }
        if (running.isNotEmpty()) resBox.addView(text("Running at $running", 11f, R.color.muted).also {
            it.setPadding(0, dp(2), 0, 0)
        })
        if (note.isNotEmpty()) resBox.addView(text(note, 11f, R.color.warning).also { it.setPadding(0, dp(2), 0, 0) })
        if (lines.size >= 2) resBox.addView(text("1080p: the smoothest live view (the 3D build uses at most 768 px " +
            "of a segment). Higher: finer segments, more work for the phone. A resolution this phone can't " +
            "take steps down by itself.", 10.5f, R.color.faint))
    }

    private fun buildControls(items: List<ControlItem>, none: Boolean) {
        controlsBox.removeAllViews()
        rows.clear()
        if (items.isEmpty()) {
            controlsBox.addView(text(if (none) "No scanner: plug it into the phone." else
                "This scanner has no settings that can be changed.", 12f, R.color.muted).also {
                it.setPadding(0, dp(10), 0, 0)
            })
            refreshLock(false)
            return
        }
        val by = items.associateBy { it.key }
        for ((group, keysIn) in GROUPS) {
            val here = keysIn.mapNotNull { by[it] }
            if (here.isEmpty()) continue
            controlsBox.addView(text(group.uppercase(), 10f, R.color.muted, bold = true).also {
                it.letterSpacing = 0.08f
                it.setPadding(0, dp(12), 0, dp(2))
            })
            for (it in here) {
                val r = when {
                    it.key == "ae_priority" -> boostRow(it.copy())
                    it.options != null -> menuRow(it.copy())
                    else -> rangeRow(it.copy())
                }
                rows[it.key] = r
                controlsBox.addView(r.root)
                show(r)
            }
        }
        if (host.linked) controlsBox.addView(text("Linked to ${host.pcName}: the PC keeps these settings too, " +
            "and puts them back if the scanner changes them by itself.", 10.5f, R.color.faint).also {
            it.setPadding(0, dp(10), 0, 0)
        })
        refreshLock(false)
    }

    private fun rangeRow(c: ControlItem): Row {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val r = Row(c, box)
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(text(LABELS[c.key] ?: c.key, 13f, R.color.text, medium = true).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        r.value = text("", 12f, R.color.muted).also {
            it.gravity = Gravity.END
            it.minWidth = dp(64)
            head.addView(it)
        }
        if (c.autoSupported) {
            head.addView(text("Auto", 11f, R.color.muted).also { it.setPadding(dp(10), 0, dp(2), 0) })
            r.auto = switch(c.auto) { on ->
                r.touchedMs = SystemClock.uptimeMillis()
                r.item.auto = on
                host.setControl(c.key, null, on)
                show(r)
                refreshLock(false)
            }.also { head.addView(it) }
        }
        head.addView(resetButton(r))
        box.addView(head)
        val sc = Scale(c)
        r.seek = SeekBar(ctx).apply {
            max = sc.steps
            progressTintList = ColorStateList.valueOf(color(R.color.accent))
            thumbTintList = ColorStateList.valueOf(color(R.color.accent2))
            progressBackgroundTintList = ColorStateList.valueOf(color(R.color.border))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val v = sc.value(p)
                    r.item.value = v
                    r.touchedMs = SystemClock.uptimeMillis()
                    r.value?.text = fmt(c, v)
                    showTip(r)
                    val now = SystemClock.uptimeMillis()
                    if (now - r.lastSendMs >= 150) {
                        r.lastSendMs = now
                        host.setControl(c.key, v, null)
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar) {
                    r.dragging = true
                }

                override fun onStopTrackingTouch(sb: SeekBar) {
                    r.dragging = false
                    r.touchedMs = SystemClock.uptimeMillis()
                    host.setControl(c.key, sc.value(sb.progress), null)
                }
            })
        }
        box.addView(r.seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)))
        if (c.key == "exposure") {
            r.tip = text("More light: raise the Sensitivity, or set Light intake to Auto with Low-light boost on.", 10.5f,
                R.color.warning).also {
                it.visibility = View.GONE
                box.addView(it)
            }
        }
        return r
    }

    /** Anti-flicker and the like: a few named choices side by side. */
    private fun menuRow(c: ControlItem): Row {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val r = Row(c, box)
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(text(LABELS[c.key] ?: c.key, 13f, R.color.text, medium = true).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val chips = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val list = ArrayList<Pair<Int, TextView>>()
        for ((v, name) in c.options ?: emptyList()) {
            val t = text(name, 12f, R.color.text, medium = true).also {
                it.gravity = Gravity.CENTER
                it.setPadding(dp(10), dp(5), dp(10), dp(5))
                it.setOnClickListener { _ ->
                    r.item.value = v
                    r.touchedMs = SystemClock.uptimeMillis()
                    host.setControl(c.key, v, null)
                    show(r)
                }
            }
            chips.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginStart = dp(4) })
            list.add(v to t)
        }
        r.chips = list
        head.addView(chips)
        box.addView(head)
        return r
    }

    /** Low-light boost: on or off, with what it does. */
    private fun boostRow(c: ControlItem): Row {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val r = Row(c, box)
        val txt = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        txt.addView(text(LABELS[c.key]!!, 13f, R.color.text, medium = true))
        r.value = text("", 11f, R.color.muted).also { txt.addView(it) }
        box.addView(txt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.choice = switch(c.value > c.min) { on ->
            r.item.value = if (on) c.max else c.min
            r.touchedMs = SystemClock.uptimeMillis()
            host.setControl(c.key, r.item.value, null)
            show(r)
        }.also { box.addView(it) }
        return r
    }

    private fun resetButton(r: Row) = ImageButton(ctx).apply {
        setImageResource(R.drawable.ic_rescan)
        imageTintList = ColorStateList.valueOf(color(R.color.faint))
        setBackgroundResource(R.drawable.icon_btn_bg)
        contentDescription = "Back to the scanner's default"
        setPadding(dp(7), dp(7), dp(7), dp(7))
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).also { it.marginStart = dp(4) }
        setOnClickListener {
            r.touchedMs = 0L
            host.resetControl(r.item.key)
        }
    }

    /** A row shows its setting's value (and automatic state) as kept in `item`. */
    private fun show(r: Row) {
        val c = r.item
        r.auto?.let { setQuiet(it, c.auto) }
        r.seek?.let {
            val sc = Scale(c)
            it.isEnabled = !c.auto
            it.alpha = if (c.auto) 0.45f else 1f
            if (!r.dragging) it.progress = sc.pos(c.value)
        }
        if (r.choice != null) {
            val on = c.value > c.min
            setQuiet(r.choice!!, on)
            r.value?.text = if (on) "On · brighter in dark rooms (the live view may run slower)"
            else "Off · a steady, smooth live view"
        } else if (r.seek != null) {
            r.value?.text = if (c.auto) "Auto" else fmt(c, c.value)
        }
        for ((v, t) in r.chips) {
            val sel = v == c.value
            t.background = if (sel) round(color(R.color.accent), color(R.color.accent2), 9)
            else round(color(R.color.card), color(R.color.border), 9)
            t.setTextColor(if (sel) Color.WHITE else color(R.color.muted))
        }
        showTip(r)
    }

    private fun showTip(r: Row) {
        val t = r.tip ?: return
        val c = r.item
        val want = !c.auto && Scale(c).pos(c.value) >= 0.85 * Scale(c).steps
        t.visibility = if (want) View.VISIBLE else View.GONE
    }

    // ================================================================ scan options
    private fun buildOptions() {
        val o = host.options()
        optionsBox.removeAllViews()
        linkNote.text = if (host.linked) "Linked to ${host.pcName}: these are the PC's too, and change there as well."
        else "Scanning on the phone alone: kept on this phone."
        optionsBox.addView(optionRow("Aim assist", if (o.guided) "Rings of targets to aim at, one after the other"
        else "Off: free scanning, a new segment at each new angle", o.guided) { host.setOption("guided", it) })
        // the overlap that starts a new segment (free scanning)
        val ov = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
            alpha = if (o.guided) 0.45f else 1f
        }
        val ovHead = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ovHead.addView(text("New segment at an overlap of", 13f, R.color.text, medium = true).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val ovVal = text("${(o.overlap * 100).roundToInt()}%", 12f, R.color.muted).also { ovHead.addView(it) }
        ov.addView(ovHead)
        ov.addView(SeekBar(ctx).apply {
            max = 50                                      // 40 .. 90 %
            progress = ((o.overlap * 100).roundToInt() - 40).coerceIn(0, 50)
            isEnabled = !o.guided
            progressTintList = ColorStateList.valueOf(color(R.color.accent))
            thumbTintList = ColorStateList.valueOf(color(R.color.accent2))
            progressBackgroundTintList = ColorStateList.valueOf(color(R.color.border))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) ovVal.text = "${p + 40}%"
                }

                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {
                    host.setOption("overlap", (sb.progress + 40) / 100.0)
                }
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)))
        ov.addView(text("Lower: fewer segments, further apart.  Higher: more, closer together.", 10.5f, R.color.faint))
        optionsBox.addView(ov)
        optionsBox.addView(optionRow("Closer detail", "A new segment when you move closer to what you scanned " +
            "(or step back): the fine detail and the wide shape", o.closer) { host.setOption("closer", it) })
        optionsBox.addView(optionRow("Walking around", "A new segment when you walk along the scene or around an " +
            "object, still pointing the same way: it looks different from there", o.moving) {
            host.setOption("moving", it)
        })
        optionsBox.addView(optionRow("3D grid", "The live grid over the view as you scan", o.grid) {
            host.setOption("grid", it)
        })
        if (host.linked) optionsBox.addView(optionRow("Live view on the PC", if (o.liveToPc)
            "The PC shows what the scanner sees" else "Off: only here (the scan still goes to the PC)", o.liveToPc) {
            host.setOption("live", it)
        })
        // sounds
        optionsBox.addView(text("SOUND", 10f, R.color.muted, bold = true).also {
            it.letterSpacing = 0.08f
            it.setPadding(0, dp(14), 0, 0)
        })
        optionsBox.addView(optionRow("Scan sounds", "", o.sounds) {
            host.setOption("sounds", it)
        })
        // the cloud, for scans made on this phone
        optionsBox.addView(text("CLOUD BUILDS FROM THIS PHONE", 10f, R.color.muted, bold = true).also {
            it.letterSpacing = 0.08f
            it.setPadding(0, dp(14), 0, 0)
        })
        optionsBox.addView(optionRow("Refine surfaces", "Straighter walls and floors (takes a little longer)",
            o.refine) { host.setOption("refine", it) })
    }

    private fun optionRow(title: String, sub: String, on: Boolean, change: (Boolean) -> Unit): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val txt = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        txt.addView(text(title, 13f, R.color.text, medium = true))
        if (sub.isNotEmpty()) txt.addView(text(sub, 11f, R.color.muted))
        box.addView(txt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = switch(on, change)
        box.addView(sw)
        box.setOnClickListener { sw.toggle() }
        return box
    }

    // ================================================================ helpers
    private class Scale(val c: ControlItem) {
        val log = c.key == "exposure" && c.fmt == "100us" && c.max > max(c.min, 1) * 4
        private val lo = ln(max(c.min, 1).toDouble())
        private val hi = ln(max(c.max, 2).toDouble())
        private val span = max(1, c.max - c.min)
        val steps = if (log) 1000 else min(1000, span)

        fun pos(v: Int): Int = when {
            log -> ((ln(v.coerceIn(max(c.min, 1), c.max).toDouble()) - lo) / (hi - lo) * 1000).roundToInt()
            span <= 1000 -> (v - c.min).coerceIn(0, span)
            else -> ((v - c.min).toDouble() / span * 1000).roundToInt().coerceIn(0, 1000)
        }

        fun value(p: Int): Int = when {
            log -> exp(lo + p / 1000.0 * (hi - lo)).roundToInt().coerceIn(c.min, c.max)
            span <= 1000 -> (c.min + p).coerceIn(c.min, c.max)
            else -> (c.min + p / 1000.0 * span).roundToInt().coerceIn(c.min, c.max)
        }
    }

    private fun card(parent: LinearLayout, title: String, icon: Int): LinearLayout {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card_bg)
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        box.addView(TextView(ctx, null, 0, R.style.SectionTitle).apply {
            text = title
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            setPadding(0, 0, 0, dp(6))
        })
        parent.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(10) })
        return box
    }

    // a switch set to what a fresh read says must not send that back as a change
    private var quiet = false

    private fun setQuiet(sw: Switch, v: Boolean) {
        if (sw.isChecked == v) return
        quiet = true
        try {
            sw.isChecked = v
        } finally {
            quiet = false
        }
    }

    private fun switch(on: Boolean, change: (Boolean) -> Unit) = Switch(ctx).apply {
        isChecked = on
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(color(R.color.accent2), color(R.color.muted)))
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.argb(140, 47, 123, 255), color(R.color.border)))
        setOnCheckedChangeListener { _, v -> if (!quiet) change(v) }
    }

    private fun text(t: String, size: Float, col: Int, medium: Boolean = false, bold: Boolean = false) =
        TextView(ctx).apply {
            text = t
            textSize = size
            setTextColor(color(col))
            if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun round(fill: Int, stroke: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(max(1, dp(1)), stroke)
    }

    private fun color(id: Int) = ctx.getColor(id)

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    companion object {
        val LOCK_KEYS = setOf("exposure", "white_balance", "focus", "gain")
        /**
         * 1.1.9.3: the scanner's words, none of a camera's: light intake (exposure time),
         * sensitivity (gain), colour temperature (white balance), working distance (focus:
         * where the scanner is sharp), magnification (zoom); the group "Distance" (was Lens).
         */
        val LABELS = linkedMapOf(
            "exposure" to "Light intake", "ae_priority" to "Low-light boost", "gain" to "Sensitivity",
            "brightness" to "Brightness", "contrast" to "Contrast", "gamma" to "Gamma",
            "backlight" to "Backlight compensation", "powerline" to "Anti-flicker",
            "white_balance" to "Colour temperature", "saturation" to "Saturation", "hue" to "Hue",
            "sharpness" to "Sharpness", "focus" to "Working distance", "zoom" to "Magnification")
        val GROUPS = listOf(
            "Light" to listOf("exposure", "ae_priority", "gain", "brightness", "contrast", "gamma", "backlight",
                "powerline"),
            "Colour" to listOf("white_balance", "saturation", "hue"),
            "Detail" to listOf("sharpness"),
            "Distance" to listOf("focus", "zoom"))

        /** A setting's value as the user reads it (exposure in sensor terms: milliseconds). */
        fun fmt(c: ControlItem, v: Int): String = when {
            c.key == "exposure" && c.fmt == "100us" -> {
                val ms = v / 10.0
                when {
                    ms >= 1000 -> "%.1f s".format(ms / 1000)
                    ms < 10 -> "%.1f ms".format(ms)
                    else -> "%.0f ms".format(ms)
                }
            }
            c.key == "white_balance" -> "$v K"
            else -> "$v"
        }
    }
}
