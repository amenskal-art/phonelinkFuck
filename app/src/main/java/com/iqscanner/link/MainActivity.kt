package com.iqscanner.link

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * IQScanner Link: the 3D scanner plugged into this phone, streamed live to IQScanner
 * on the PC over Wi-Fi.  The phone follows the scanner's own motion from its frames
 * (VisualTracker), runs the PC's aim assist and tells the PC when to take a view;
 * the PC is the master of the scan and of the settings (shown here read-only).
 */
class MainActivity : Activity(), LinkClient.Listener, ScannerSource.Callback, PairScanner.Listener {

    private lateinit var prefs: PhonePrefs
    private lateinit var link: LinkClient
    private lateinit var scanner: ScannerSource
    @Volatile private var tracker: VisualTracker? = null
    private val aim = AimAssist()
    private val ui = Handler(Looper.getMainLooper())
    private val viewExec = Executors.newSingleThreadExecutor()
    private val controlExec = Executors.newSingleThreadExecutor()
    // a phone scan going to the PC, or being built in the cloud: one at a time, on its own thread
    private val scanExec = Executors.newSingleThreadExecutor()

    // views
    private lateinit var root: FrameLayout
    private lateinit var liveArea: FrameLayout
    private lateinit var hud: HudView
    private lateinit var panel: LinearLayout
    private lateinit var overlay: FrameLayout
    private lateinit var card: View
    private lateinit var cardIcon: ImageView
    private lateinit var cardTitle: TextView
    private lateinit var cardText: TextView
    private lateinit var cardButton: Button
    private lateinit var titleView: TextView
    private lateinit var btnInfo: ImageButton
    private lateinit var btnScan: Button
    private lateinit var btnView: Button
    private lateinit var btnSpot: Button
    private lateinit var btnRescan: Button
    private lateinit var btnBuild: Button
    private lateinit var statusPc: TextView
    private lateinit var statusPcIcon: ImageView
    private lateinit var statusScanner: TextView
    private lateinit var statusScannerIcon: ImageView
    private lateinit var statusTrack: TextView
    private lateinit var statusTrackIcon: ImageView
    private lateinit var scanMode: TextView
    private lateinit var tileViews: TextView
    private lateinit var tileTargets: TextView
    private lateinit var tileStream: TextView
    private lateinit var buildCard: LinearLayout
    private lateinit var buildRows: LinearLayout
    private lateinit var buildNote: TextView
    private lateinit var buildTitle: TextView
    private lateinit var buildFold: ImageButton
    private lateinit var buildClose: ImageButton
    private lateinit var buildBody: LinearLayout
    private lateinit var btnLink: Button
    private lateinit var rowStream: View
    private lateinit var swStream: android.widget.Switch
    private lateinit var streamText: TextView
    private lateinit var streamIcon: ImageView
    /** The live picture goes to the PC too (the user's choice: off keeps it on the phone). */
    @Volatile private var liveToPc = true
    /** ... and while the PC checks the picture (Lock now), whatever the choice. */
    @Volatile private var liveBurstUntil = 0L
    private var settingsScreen: SettingsScreen? = null
    @Volatile private var cloudUsage: CloudUsage? = null
    private val recentGaps = ArrayDeque<Pair<Long, Long>>()            // (when, longest frame gap) for the developer line
    private var usageAskedMs = 0L
    private lateinit var rowCloud: View
    private lateinit var statusCloud: TextView
    @Volatile private var lockBusy = false
    private lateinit var pairView: View
    private lateinit var pairPreview: TextureView
    private lateinit var pairStatus: TextView
    private lateinit var pairCancel: Button

    // state
    @Volatile private var pcSettings = JSONObject()
    @Volatile private var scanningNow = false
    /** Scanning or paused; a change sounds (a rising sweep to start, a falling one to pause). */
    private var scanning: Boolean
        get() = scanningNow
        set(v) {
            val was = scanningNow
            scanningNow = v
            if (v != was && resumed) sounds?.play(if (v) SoundSynth.Kind.START else SoundSynth.Kind.PAUSE)
        }
    private var sounds: ScanSounds? = null
    @Volatile private var resumed = false
    @Volatile private var lastGuideStatus = ""
    @Volatile private var pcViews = 0
    @Volatile private var refusedReason = ""
    private var viewNumber = 0
    private val runId = UUID.randomUUID().toString().substring(0, 8)
    private var encoder: Thread? = null
    @Volatile private var encoderGen = 0
    private var tracking: Thread? = null
    @Volatile private var trackGen = 0
    @Volatile private var lastStatusMs = 0L
    private lateinit var keeper: ControlKeeper
    // scans made on the phone alone (no PC at hand): kept here, sent to the PC later or built in the cloud
    private lateinit var scans: PhoneScans
    @Volatile private var offline: PhoneScan? = null       // the one being made now
    @Volatile private var sender: ScanSender? = null
    @Volatile private var cloudJob: CloudBuild? = null
    private val sendQueue = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private var scansPanel: FrameLayout? = null
    private var scansList: LinearLayout? = null
    private var viewerBox: FrameLayout? = null
    private var viewerGl: PointCloudView? = null
    private lateinit var btnScans: ImageButton
    private val controlTickQueued = AtomicBoolean(false)
    private var ctlStuckLogged = false
    private val titleTaps = ArrayList<Long>()
    private var buildHideAt = 0L
    // the build card: the last steps shown, and the user's choices for this build
    private var buildRowsNow: List<Triple<String, String, String>> = emptyList()
    private var buildDoneNow = false
    private var buildFailedNow = false
    private var buildHidden = false        // hidden by the user: back when the model is ready (or failed)
    private var buildOver = true           // the last build is over: the next BUILD starts a new one
    /** Whose build the card shows: "pc" (the PC's steps) or "phone" (a phone scan built in the cloud). */
    private var buildWhere = "pc"
    /** Each press of Build (linked), and whether the PC has answered it with its steps. */
    private var buildAsk = 0
    @Volatile private var pcBuildHeard = false
    /** The phone scan whose cloud build the card shows (buildWhere "phone"). */
    private var phoneBuildId = ""
    private var viewBitmap: Bitmap? = null          // only on the view thread
    @Volatile private var liveSize = ""
    private var panelBase = 0
    private var pairScanner: PairScanner? = null
    private var lastBadCode = ""
    private var pairAfterPermission = false
    private val pendingControls = HashMap<String, JSONObject>()     // a setting's newest value, not yet applied
    private var wifiLock: WifiManager.WifiLock? = null

    // ================================================================ life cycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            // the live view runs under the screen's camera cut-out too (no bar at the side)
            window.attributes = window.attributes.also {
                it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        setContentView(R.layout.activity_main)
        prefs = PhonePrefs(this)
        link = LinkClient(prefs, this)
        scanner = ScannerSource(prefs, this)
        keeper = ControlKeeper(prefs.lockStore())
        sounds = ScanSounds(this).also { it.enabled = prefs.sounds }
        scans = PhoneScans(File(filesDir, "scans"))
        scans.tidy()
        root = findViewById(R.id.root)
        liveArea = findViewById(R.id.live_area)
        hud = findViewById(R.id.hud)
        panel = findViewById(R.id.panel)
        overlay = findViewById(R.id.overlay)
        card = findViewById(R.id.card)
        cardIcon = findViewById(R.id.card_icon)
        cardTitle = findViewById(R.id.card_title)
        cardText = findViewById(R.id.card_text)
        cardButton = findViewById(R.id.card_button)
        titleView = findViewById(R.id.title)
        btnInfo = findViewById(R.id.btn_info)
        btnScans = findViewById(R.id.btn_scans)
        btnScan = findViewById(R.id.btn_scan)
        btnView = findViewById(R.id.btn_view)
        btnSpot = findViewById(R.id.btn_spot)
        btnRescan = findViewById(R.id.btn_rescan)
        btnBuild = findViewById(R.id.btn_build)
        statusPc = findViewById(R.id.status_pc)
        statusPcIcon = findViewById(R.id.status_pc_icon)
        statusScanner = findViewById(R.id.status_scanner)
        statusScannerIcon = findViewById(R.id.status_scanner_icon)
        statusTrack = findViewById(R.id.status_track)
        statusTrackIcon = findViewById(R.id.status_track_icon)
        scanMode = findViewById(R.id.scan_mode)
        tileViews = findViewById(R.id.tile_views)
        tileTargets = findViewById(R.id.tile_targets)
        tileStream = findViewById(R.id.tile_stream)
        buildCard = findViewById(R.id.build_card)
        buildRows = findViewById(R.id.build_rows)
        buildNote = findViewById(R.id.build_note)
        buildTitle = findViewById(R.id.build_title)
        buildFold = findViewById(R.id.build_fold)
        buildClose = findViewById(R.id.build_close)
        buildBody = findViewById(R.id.build_body)
        btnLink = findViewById(R.id.btn_link)
        rowCloud = findViewById(R.id.row_cloud)
        statusCloud = findViewById(R.id.status_cloud)
        cloudUsage = CloudUsage.fromString(prefs.usage)
        rowStream = findViewById(R.id.row_stream)
        swStream = findViewById(R.id.sw_stream)
        streamText = findViewById(R.id.stream_text)
        streamIcon = findViewById(R.id.stream_icon)
        liveToPc = prefs.liveToPc
        aim.guided = prefs.guided
        aim.overlapTrigger = prefs.overlap
        aim.hfovDeg = prefs.hfov
        aim.distanceOn = prefs.closer
        aim.movingOn = prefs.moving
        hud.gridOn = prefs.grid
        swStream.isChecked = liveToPc
        showStreamChoice()
        swStream.setOnCheckedChangeListener { _, on -> setLiveToPc(on) }
        rowStream.setOnClickListener { swStream.toggle() }
        pairView = findViewById(R.id.pair_view)
        pairPreview = findViewById(R.id.pair_preview)
        pairStatus = findViewById(R.id.pair_status)
        pairCancel = findViewById(R.id.pair_cancel)
        panelBase = resources.getDimensionPixelSize(R.dimen.panel_width)
        hud.aim = aim
        hud.onStart = { startOrPause() }
        liveArea.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            if (r - l != or_ - ol || b - t != ob - ot) fitLiveView()
        }
        overlay.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or_, _ ->
            if (r - l != or_ - ol) overlay.post { fitCards() }
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            // the panel keeps clear of a cut-out on its side; the live view runs under one
            val right = if (Build.VERSION.SDK_INT >= 28) insets.displayCutout?.safeInsetRight ?: 0 else 0
            setPanelWidth(panelBase + right, right)
            insets
        }
        btnScan.setOnClickListener { startOrPause() }
        btnView.setOnClickListener { if (scanning) takeView("manual") else toast("Press Start first") }
        btnSpot.setOnClickListener {
            aim.newSpot(tracker?.pose())
            tracker?.goOn()
            if (link.isLinked) link.command("new_spot")
            hud.info("New spot: fresh targets around you")
        }
        btnRescan.setOnClickListener {
            val off = offline
            if (off != null) {
                confirm("Re-scan from scratch?", "The ${off.views} segments of this phone scan are deleted and you " +
                    "start again.", "Delete and start again") { discardOffline() }
            } else {
                confirm("Re-scan from scratch?", "The scanned segments are deleted on the PC and you start again.",
                    "Delete and start again") { link.command("rescan") }
            }
        }
        btnBuild.setOnClickListener {
            val off = offline
            if (off != null) {
                if (off.views < 2) toast("Scan at least 2 segments first")
                else buildOffline(off)
            } else if (pcViews < 2) toast("Scan at least 2 segments first")
            else confirm("Build the 3D model?", "The PC builds the 3D model from the $pcViews scanned segments and shows it.",
                "Build 3D") {
                // the card at once (1.1.9.3: the PC's first word could take half a minute)
                showBuildStart("pc", BUILD_STEPS.map { it.second }, "Asking the PC to build…")
                link.command("finish")
                val asked = ++buildAsk
                ui.postDelayed({
                    // no word from the PC at all: say so instead of a step that never moves
                    if (asked == buildAsk && buildWhere == "pc" && !buildOver && !pcBuildHeard) {
                        buildOver = true
                        setVisible(buildCard, false)
                        hud.notice("The PC did not start the build: look at IQScanner on the PC")
                    }
                }, PC_BUILD_WAIT_MS)
            }
        }
        btnInfo.setOnClickListener { openSettings() }
        btnScans.setOnClickListener { openScans() }
        // the build card: folded to one line, or hidden, so it never has to cover the view
        buildFold.setOnClickListener {
            prefs.buildFolded = !prefs.buildFolded
            applyBuildFold()
        }
        findViewById<View>(R.id.build_head).setOnClickListener {
            if (prefs.buildFolded) {
                prefs.buildFolded = false
                applyBuildFold()
            }
        }
        buildNote.setOnClickListener {
            if (buildWhere == "phone") scans.get(phoneBuildId)?.takeIf { it.hasResult }?.let { openViewer(it) }
        }
        buildClose.setOnClickListener {
            buildHidden = true
            setVisible(buildCard, false)
            toast(getString(R.string.build_hidden))
        }
        btnLink.setOnClickListener { openPairing() }
        pairCancel.setOnClickListener { closePairing() }
        titleView.setOnClickListener { tapTitle() }
        hideSystemBars()
        refreshUi()
    }

    override fun onStart() {
        super.onStart()
        holdWifi(true)
        link.start()
        if (hasPermission()) scanner.start()
        resumeCloudBuilds()
        startTracking()
        startEncoder()
        ui.post(ticker)
    }

    /** Once a second: status to the PC, the settings watchdog, a stopped picture, the panel's figures. */
    private val ticker: Runnable = object : Runnable {
        override fun run() {
            sendStatus()
            if (scanner.state == ScannerSource.State.LIVE) scheduleControlTick()
            scanner.checkStall()
            refreshUi()
            hud.postInvalidateOnAnimation()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        viewerGl?.onResume()
        hideSystemBars()
        if (pairView.visibility == View.VISIBLE) pairScanner?.start()      // the code reader, as left
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        viewerGl?.onPause()
        pairScanner?.stop()                  // the camera is free for other apps while away
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            viewerBox != null -> closeViewer()
            scansPanel != null -> closeScans()
            pairView.visibility == View.VISIBLE -> closePairing()
            else -> super.onBackPressed()
        }
    }

    override fun onStop() {
        super.onStop()
        if (offline != null) scanning = false       // a phone scan waits, paused (its views are on disk)
        ui.removeCallbacks(ticker)
        stopEncoder()
        stopTracking()
        scanner.stop()
        link.stop()
        holdWifi(false)
    }

    /**
     * Keeps the Wi-Fi out of its power saving while the app is on screen: a phone's Wi-Fi
     * dozing between beacons stalls the stream for moments, and TCP then waits longer
     * still before it sends again (the link to the PC dropped "for no reason").
     */
    private fun holdWifi(on: Boolean) {
        try {
            if (on) {
                var l = wifiLock
                if (l == null) {
                    val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager ?: return
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    l = wm.createWifiLock(mode, "IQScannerLink:stream").also { it.setReferenceCounted(false) }
                    wifiLock = l
                }
                if (!l!!.isHeld) l.acquire()
            } else {
                wifiLock?.let { if (it.isHeld) it.release() }
            }
        } catch (_: RuntimeException) {
            // (no Wi-Fi service, or not allowed: the link works without it)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        pairScanner?.release()
        pairScanner = null
        viewExec.shutdownNow()
        controlExec.shutdownNow()
        cloudJob?.cancelled = true
        sender?.cancelled = true
        scanExec.shutdownNow()
        sounds?.close()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    private fun hasPermission() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSION && hasPermission()) {
            scanner.start()
            if (pairAfterPermission) openPairing()
        }
        pairAfterPermission = false
        refreshUi()
    }

    private fun setPanelWidth(width: Int, padEnd: Int) {
        val lp = panel.layoutParams
        if (lp.width != width) {
            lp.width = width
            panel.layoutParams = lp
            panel.setPadding(0, 0, padEnd, 0)
            for (v in listOf<View>(liveArea, hud, overlay)) {
                val m = v.layoutParams as ViewGroup.MarginLayoutParams
                m.marginEnd = width
                v.layoutParams = m
            }
        }
    }

    // ================================================================ the live view (16:9, filled)
    /**
     * The picture fills the area left of the panel (16:9, cropped at the top and bottom,
     * never bars at the sides): HudView draws it, each frame with the grid found for it.
     * (1.1.9.2: the library's own preview no longer runs into a hidden surface under it.)
     */
    private fun fitLiveView() {
        val aw = liveArea.width
        val ah = liveArea.height
        val fw = if (scanner.width > 0) scanner.width else 16
        val fh = if (scanner.height > 0) scanner.height else 9
        if (aw <= 0 || ah <= 0) return
        hud.frameW = fw
        hud.frameH = fh
        aim.aspect = fw.toDouble() / fh
    }

    // ================================================================ scanner (USB)
    override fun onScannerState(state: ScannerSource.State, text: String) {
        ui.post { refreshUi() }
    }

    override fun onScannerLive(id: ScannerId, w: Int, h: Int) {
        ui.post {
            fitLiveView()
            refreshUi()
        }
        sendStatus(force = true)
    }

    override fun onScannerNote(text: String) {
        ui.post {
            hud.info("Resolution stepped down", text)
            refreshSettingsControls()
        }
    }

    override fun onScannerControlsReady() {
        controlExec.execute {
            val b = scanner.settings()
            val id = scanner.id
            if (b == null || id == null) return@execute
            keeper.opened(b, id.key)            // its kept values go back on it, then its settings are read
            sendReport(keeper.report(force = true))
        }
    }

    // ================================================================ following the scanner
    /** The scanner's own motion from its frames: every new frame, on this thread. */
    private fun startTracking() {
        val g = ++trackGen
        tracking = Thread({
            // 1.1.9.2: a display thread's priority, as it makes every picture the screen shows
            // (it ran at the default, behind the screen's own threads, on a busy phone)
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            } catch (_: Exception) {
            }
            var seq = 0L
            var reuse: ByteArray? = null
            var reuseArgb: IntArray? = null
            while (trackGen == g) {
                if (scanner.state != ScannerSource.State.LIVE) {
                    try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                    continue
                }
                // the frame to follow and, of the very same frame, the picture the screen shows
                val fr = scanner.frames.newerBoth(seq, reuseArgb, reuse, 200) ?: continue
                seq = fr.seq
                reuse = fr.gray
                reuseArgb = fr.argb
                var tr = tracker
                if (tr == null || tr.w != fr.gw || tr.h != fr.gh) {
                    tr = VisualTracker(fr.gw, fr.gh)     // (another scanner mode: start afresh)
                    tracker = tr
                }
                tr.hfovDeg = aim.hfovDeg
                // 1.1.9.4: a picture only partly from its frame (it lost data on its way over USB:
                // the rows below are older) is shown, not followed: older rows would look still
                if (fr.fresh < TRACK_FRESH) {
                    showUntracked(tr, fr)
                    continue
                }
                try {
                    tr.process(fr.gray, fr.tNs)
                } catch (_: RuntimeException) {
                    continue
                }
                onTracked(tr, fr)
            }
        }, "iqs-track").apply { isDaemon = true; start() }
    }

    private fun stopTracking() {
        trackGen++
        tracking?.interrupt()
        tracking = null
    }

    /** 1.1.9.4: a picture shown without being followed: with the last pose, its grid fading meanwhile. */
    private fun showUntracked(tr: VisualTracker, fr: FrameHub.Both) {
        val bmp = hud.spareBitmap(fr.w, fr.h)
        bmp.setPixels(fr.argb, 0, fr.w, 0, 0, fr.w, fr.h)
        hud.showFrame(HudView.Shown(bmp, fr.w, fr.h, fr.tNs, null, tr.shownPose()))
    }

    private fun onTracked(tr: VisualTracker, fr: FrameHub.Both) {
        val p = tr.pose()
        val ok = tr.state == VisualTracker.State.TRACKING
        val now = SystemClock.uptimeMillis()
        val live = scanner.state == ScannerSource.State.LIVE
        // where the scanned parts lie in this very frame (null: its motion is not known)
        val trk = tr.tracks?.takeIf { it.tNs == fr.tNs }
        val reason = aim.update(p, now, scanning && live && (link.isLinked || offline != null), ok,
            tr.sharp >= SHARP_OK, tr.reason, Closeness.of(trk, aim.hfovDeg), tr.sameness, tr.samenessId)
        if (reason != null) ui.post { takeView(reason) }
        val gs = aim.guide.status
        if (gs != lastGuideStatus) {
            if (gs == "complete" && lastGuideStatus.isNotEmpty()) sounds?.play(SoundSynth.Kind.COMPLETE)
            if (gs == "lost" && scanning) sounds?.play(SoundSynth.Kind.WARN)
            lastGuideStatus = gs
        }
        hud.tracker = tr
        val shownPose = tr.shownPose()
        hud.pose = shownPose
        hud.tracking = ok
        hud.sharp = tr.sharp
        hud.speedDegS = tr.speedDegS
        // the screen shows this frame with what was found for this frame (the views' places
        // only when its motion was known: else the last ones, fading).  Its picture is filled
        // here, on this thread: the screen's thread only draws it.
        val bmp = hud.spareBitmap(fr.w, fr.h)
        bmp.setPixels(fr.argb, 0, fr.w, 0, 0, fr.w, fr.h)
        hud.showFrame(HudView.Shown(bmp, fr.w, fr.h, fr.tNs, trk, shownPose))
        if (now - lastStatusMs > 250) sendStatus()
    }

    // ================================================================ views
    /** Take one scan view now: the next full-size frame, as a high-quality JPEG. */
    private fun takeView(reason: String) {
        val off = offline
        if (scanner.state != ScannerSource.State.LIVE || (!link.isLinked && off == null)) {
            aim.viewSkipped()
            return
        }
        val tr = tracker
        if (aim.views.isEmpty()) tr?.reanchor()         // the first view: level, facing ahead
        val p = tr?.pose()
        val ok = tr?.state == VisualTracker.State.TRACKING
        val now = SystemClock.uptimeMillis()
        viewNumber += 1
        val number = viewNumber
        aim.recordView(if (ok) p else null, now, number)
        tr?.addKeyframe(number)
        val sub = when (reason) {
            "anchor" -> "Anchor of the scan"
            "aim" -> "Target locked  ·  ${aim.targetsDone()}/${aim.targets.size} done"
            "closer" -> "Closer  ·  finer detail"
            "moved" -> "New viewpoint  ·  it looks different from here"
            "wider" -> "Stepped back  ·  the wider shape"
            else -> ""
        }
        hud.viewTaken(number, sub)
        sounds?.play(if (reason == "closer" || reason == "wider") SoundSynth.Kind.CLOSER else SoundSynth.Kind.SEGMENT)
        val meta = JSONObject().put("index", number).put("uid", "$runId-$number").put("reason", reason)
            .put("t", System.currentTimeMillis()).put("scan", scanKey())
        if (p != null && ok) meta.put("pose", poseJson(p))
        viewExec.execute {
            // (1.1.9.4: from a frame that came whole: on a USB losing packets now and then the
            // next one or two may not; more time for one)
            val full = scanner.frames.takeFull(1500)
            if (full == null) {
                ui.post { hud.notice("Segment skipped: the scanner sent nothing") }
                return@execute
            }
            val n = full.w * full.h * 4
            Pixels.opaque(full.rgbx, n)
            var bmp = viewBitmap
            if (bmp == null || bmp.width != full.w || bmp.height != full.h) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(full.w, full.h, Bitmap.Config.ARGB_8888)
                viewBitmap = bmp
            }
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(full.rgbx, 0, n))
            bmp.setHasAlpha(false)
            val bos = ByteArrayOutputStream(n / 6)
            bmp.compress(Bitmap.CompressFormat.JPEG, VIEW_QUALITY, bos)
            meta.put("w", full.w).put("h", full.h)
            if (off != null) {
                // kept on the phone: full size (for the PC) and the 3D engine's own size (for the cloud)
                try {
                    val got = off.addView(bos.toByteArray(), engineCopy(bmp), if (p != null && ok) poseLine(p) else null)
                    ui.post {
                        hud.views = got
                        refreshUi()
                    }
                } catch (e: Exception) {
                    ui.post { hud.notice("The segment could not be kept: ${e.message ?: "storage full?"}") }
                }
            } else {
                link.sendView(number, bos.toByteArray(), meta)
            }
        }
    }

    /**
     * A view at the 3D engine's own size (its long side MAX_SIZE, both sides multiples of
     * 16, as scanner/session.py model_size on the PC), lossless: what the cloud builds from.
     */
    private fun engineCopy(bmp: Bitmap): ByteArray? = try {
        val max = pcSettings.optInt("max_size", 512).coerceIn(256, 1024)
        val scale = max.toDouble() / maxOf(bmp.width, bmp.height)
        val w = maxOf(16, Math.round(bmp.width * scale / 16.0).toInt() * 16)
        val h = maxOf(16, Math.round(bmp.height * scale / 16.0).toInt() * 16)
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val out = ByteArrayOutputStream(w * h)
        small.compress(Bitmap.CompressFormat.PNG, 100, out)
        if (small !== bmp) small.recycle()
        out.toByteArray()
    } catch (_: Exception) {
        null
    }

    private fun poseLine(p: ScanPose): String = listOf(p.pos.x, p.pos.y, p.pos.z, p.fwd.x, p.fwd.y, p.fwd.z,
        p.up.x, p.up.y, p.up.z).joinToString(",") { "%.5f".format(java.util.Locale.ROOT, it) }

    private fun poseJson(p: ScanPose): JSONArray {
        // position + forward + up (the PC keeps them with the view)
        return JSONArray().put(p.pos.x).put(p.pos.y).put(p.pos.z).put(p.fwd.x).put(p.fwd.y).put(p.fwd.z)
            .put(p.up.x).put(p.up.y).put(p.up.z)
    }

    // ================================================================ live stream to the PC
    /**
     * The next live frame is made only when the last one has gone out: the PC always gets
     * the freshest frame and nothing waits in line behind a slow Wi-Fi.  Small frames
     * (1280 x 720, half that on a slow link) made on the scanner's thread; JPEG here.
     */
    private fun startEncoder() {
        val g = ++encoderGen
        encoder = Thread({
            var seq = 0L
            var reuse: IntArray? = null
            var half: IntArray? = null
            var bmp: Bitmap? = null
            val bos = ByteArrayOutputStream(1 shl 18)
            while (encoderGen == g) {
                if (!link.isLinked || scanner.state != ScannerSource.State.LIVE ||
                    !(liveToPc || SystemClock.uptimeMillis() < liveBurstUntil)) {
                    try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                    continue
                }
                if (!link.waitLiveSlot(250)) continue
                val s = scanner.frames.newerSmall(seq, reuse, 250) ?: continue
                seq = s.seq
                reuse = s.argb
                var w = s.w
                var h = s.h
                var px = s.argb
                if (link.liveHalf) {
                    val n = (w / 2) * (h / 2)
                    val hb = if (half != null && half.size == n) half else IntArray(n)
                    half = hb
                    Pixels.halve(px, w, h, hb)
                    px = hb
                    w /= 2
                    h /= 2
                }
                var b = bmp
                if (b == null || b.width != w || b.height != h) {
                    b?.recycle()
                    b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp = b
                }
                b.setPixels(px, 0, w, 0, 0, w, h)
                bos.reset()
                b.compress(Bitmap.CompressFormat.JPEG, link.liveQuality, bos)
                liveSize = "${w}×$h"
                val meta = JSONObject().put("seq", seq).put("w", w).put("h", h).put("t", System.currentTimeMillis())
                link.offerLive(bos.toByteArray(), meta)
            }
            bmp?.recycle()
        }, "iqs-live-encode").apply { isDaemon = true; start() }
    }

    private fun stopEncoder() {
        encoderGen++
        encoder?.interrupt()
        encoder = null
    }

    private fun showStreamChoice() {
        streamText.setText(if (liveToPc) R.string.stream_on_pc else R.string.stream_on_phone)
        streamIcon.imageTintList = ColorStateList.valueOf(getColor(if (liveToPc) R.color.accent2 else R.color.faint))
    }

    /** The live picture to the PC too, or only on the phone: the link and the scan go on either way. */
    private fun setLiveToPc(on: Boolean) {
        if (on == liveToPc) return
        liveToPc = on
        prefs.liveToPc = on
        showStreamChoice()
        sendStatus(force = true)
        hud.info(if (on) "Live view on the PC again" else "Live view on the phone only",
            if (on) "" else "The scan still goes to the PC")
        refreshUi()
    }

    // ================================================================ status to the PC
    private fun sendStatus(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastStatusMs < 250) return
        lastStatusMs = now
        if (!link.isLinked) return
        val g = aim.guide
        val tr = tracker
        val o = JSONObject()
            .put("title", g.title)
            .put("sub", g.sub)
            .put("tone", g.tone)
            .put("scanning", scanning)
            .put("coverage", JSONArray().put(aim.targetsDone()).put(aim.targets.size))
            .put("tracking", if (tr?.state == VisualTracker.State.TRACKING) "ok" else "lost")
            .put("live", liveToPc)
        val id = scanner.id
        if (id != null && scanner.state == ScannerSource.State.LIVE) {
            o.put("scanner", id.toJson().put("w", scanner.width).put("h", scanner.height).put("id", id.key))
        }
        // for the PC's log: a settings request hanging, the picture started again
        val busy = controlBusySeconds()
        if (busy >= 3) o.put("ctl_busy_s", busy)
        if (scanner.restarts > 0) o.put("restarts", scanner.restarts)
        if (scanner.state == ScannerSource.State.LIVE) {
            o.put("cam_fps", Math.round(scanner.fps * 10f) / 10f)
            // 1.1.9.4: frames that lost data on their way over the phone's USB (for the PC's log)
            scanner.health?.let { hl ->
                o.put("cam_damaged", Math.round(hl.damaged * 100f)).put("cam_partial", Math.round(hl.partial * 100f))
                    .put("cam_failed", Math.round(hl.failed * 100f))
                    .put("cam_lost_pkts", Math.round(hl.packetsLostPerS * 10f) / 10f)
            }
            // the longest wait between two of the scanner's frames since the last status (stutters)
            val gap = scanner.takeWorstGap()
            o.put("cam_gap_ms", gap)
            synchronized(recentGaps) {
                recentGaps.addLast(now to gap)
                while (recentGaps.isNotEmpty() && now - recentGaps.first().first > 10_000L) recentGaps.removeFirst()
            }
        }
        link.send(Proto.STATUS, o)
    }

    // ================================================================ scanner settings
    /**
     * The scanner's settings live on their own thread (USB requests can take a while):
     * the watchdog and a report when something changed, at most one tick waiting.
     */
    private fun scheduleControlTick() {
        if (!controlTickQueued.compareAndSet(false, true)) return
        try {
            controlExec.execute {
                controlTickQueued.set(false)
                sendReport(keeper.tick())
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            controlTickQueued.set(false)
        }
    }

    /** The scanner's settings for the PC (each with its range; "cam": which opening of the scanner). */
    private fun sendReport(r: ControlReport?) {
        if (r == null || !link.isLinked) return
        val arr = JSONArray()
        for (it in r.items) {
            val o = JSONObject().put("key", it.key).put("min", it.min).put("max", it.max).put("step", 1)
                .put("default", it.def).put("value", it.value).put("auto_supported", it.autoSupported)
                .put("auto", it.auto).put("manual_supported", true)
            if (it.fmt.isNotEmpty()) o.put("fmt", it.fmt)
            it.options?.let { opts -> o.put("options", JSONArray(opts.map { p -> JSONArray().put(p.first).put(p.second) })) }
            arr.put(o)
        }
        link.send(Proto.CONTROLS, JSONObject().put("controls", arr).put("cam", r.cam))
    }

    /** How long a settings request to the scanner has been running (0: none). */
    private fun controlBusySeconds(): Int {
        val since = keeper.busySince
        return if (since == 0L) 0 else ((System.nanoTime() / 1_000_000L - since) / 1000L).toInt()
    }

    // ================================================================ from the PC
    override fun onLinkState(state: LinkClient.State, detail: String) {
        if (state != LinkClient.State.LINKED && scanning && offline == null) scanning = false   // the PC pauses too
        ui.post { refreshUi() }
    }

    override fun onLinked() {
        refusedReason = ""
        // a scan being made on the phone alone is kept as it is (the PC's scan takes over)
        if (offline != null) ui.post {
            finishOffline(open = false)
            toast("Linked to the PC: your phone scan is kept in Scans")
        }
        sendScansList()
        hud.roomWanted = "room" in link.pcFeatures              // the grid waits a moment for the PC's room
        sendStatus(force = true)
        controlExec.execute { sendReport(keeper.reportNow()) }
        ui.post { refreshUi() }
    }

    override fun onSettings(s: JSONObject) {
        pcSettings = s
        aim.guided = s.optBoolean("aim_assist", true)
        aim.overlapTrigger = s.optDouble("overlap_trigger", 0.65)
        aim.hfovDeg = s.optDouble("hfov", 64.0)
        tracker?.hfovDeg = aim.hfovDeg
        link.maxLiveQuality = s.optInt("live_quality", 80).coerceIn(50, 95)
        hud.gridOn = s.optBoolean("grid", true)
        // kept on the phone too: the same options for scans made without the PC
        prefs.guided = aim.guided
        prefs.overlap = aim.overlapTrigger
        prefs.grid = hud.gridOn
        prefs.hfov = aim.hfovDeg
        CloudUsage.fromJson(s.optJSONObject("usage"))?.let { setUsage(it) }
        ui.post { settingsScreen?.refreshOptions() }
        val st = s.optString("scan_state", "idle")
        scanning = st == "scanning"
        val views = s.optInt("views", pcViews)
        if (views == 0 && st == "idle" && aim.views.isNotEmpty()) newScan()      // a new scan began on the PC
        pcViews = views
        hud.views = views
        hud.scanning = scanning
        ui.post { refreshUi() }
    }

    private fun newScan() {
        aim.reset()
        tracker?.forgetViews()
        link.forgetPendingViews()
        viewNumber = 0
        hud.room = null                       // the next scan's room comes with its views
        hud.dots = emptyList()
        hud.levelled = emptyMap()
        hud.gains = emptyMap()
    }

    /** This scan, for the PC's room (a ROOM of another scan is not ours). */
    private fun scanKey() = "$runId.${aim.scan}"

    /**
     * The room the PC found from the views (the true floor and walls), with one view's
     * dots (the edges of the things in it): the grid lies on the room like the PC's.
     */
    override fun onRoom(r: JSONObject) {
        val scan = r.optString("scan")
        val axes = r.optJSONArray("axes")
        val walls = r.optJSONArray("walls")
        val dots = r.optJSONArray("dots")
        val ax = DoubleArray(9) { axes?.optDouble(it, Double.NaN) ?: Double.NaN }
        val wl = DoubleArray(4) { walls?.optDouble(it, Double.NaN) ?: Double.NaN }
        val uv = IntArray(dots?.length() ?: 0) { dots?.optInt(it, 0) ?: 0 }
        val camH = r.optDouble("cam_h", RoomGrid.CAM_H)
        val ceilH = r.optDouble("ceil_h", RoomGrid.CEIL_H)
        val id = r.optInt("id", 0)
        val version = r.optInt("v", 0)
        val view = r.optInt("view", 0)
        val vp = r.optJSONArray("view_pose")
        val levelPose = if (vp != null && vp.length() == 6) DoubleArray(6) { vp.optDouble(it, Double.NaN) } else null
        val gl = r.optJSONArray("gain")
        val gainList = if (gl != null && gl.length() >= 2) IntArray(gl.length()) { gl.optInt(it, 0) } else null
        ui.post {
            if (scan != scanKey()) return@post                  // a scan that is over
            val cur = hud.room
            val shape = RoomShape.fromPc(ax, wl, camH, ceilH, id, version)
            if (shape != null && (cur == null || cur.id != id || version >= cur.version)) hud.room = shape
            val rec = aim.viewList().lastOrNull { it.number == view }
            if (rec != null && uv.size >= 2) {
                val vd = ViewDots.of(view, rec.pose, uv, aim.hfovDeg, hud.frameW / hud.frameH.toDouble())
                hud.dots = hud.dots.filter { it.number != view } + vd
            }
            // the view as the PC straightened it with its own lines (its grid stands straight on
            // the floor and along the walls), and how bright its grid is across it (fainter on
            // the furniture): from IQScanner 1.1.7 on the PC
            if (rec != null && levelPose != null) {
                ViewPoses.levelled(rec.pose, levelPose)?.let { hud.levelled = hud.levelled + (view to it) }
            }
            if (gainList != null) GainMap.of(gainList)?.let { hud.gains = hud.gains + (view to it) }
            hud.postInvalidateOnAnimation()
        }
    }

    override fun onCommand(c: JSONObject) {
        when (c.optString("cmd")) {
            "record_view" -> ui.post { if (scanning) takeView("manual") }
            "new_spot" -> {
                aim.newSpot(tracker?.pose())
                tracker?.goOn()
            }
            "rescan" -> {
                newScan()
                ui.post { hud.info("Started over: the scanned segments were deleted") }
            }
            "refused" -> {
                refusedReason = c.optString("reason", "This scanner is not the one registered on the PC.")
                ui.post { refreshUi() }
            }
            "report_controls" -> controlExec.execute { sendReport(keeper.reportNow()) }
            "send_scans" -> ui.post {                       // the PC's "Build them here"
                val waiting = scans.list().filter { it.state == PhoneScan.SAVED || it.state == PhoneScan.ERROR }
                if (waiting.isEmpty()) toast("No phone scans waiting")
                for (sc in waiting.reversed()) sendToPc(sc)
            }
            "send_scan" -> ui.post { scans.get(c.optString("scan"))?.let { sendToPc(it) } }
            // the PC checks the picture while it locks the settings: the live picture for a moment
            "live_burst" -> liveBurstUntil = SystemClock.uptimeMillis() + 1000L * c.optInt("s", 10).coerceIn(1, 30)
            // what the PC says about a change asked from here (Lock now, Automatic)
            "notice" -> ui.post {
                lockBusy = false
                val t = c.optString("text")
                if (t.isNotEmpty()) {
                    if (c.optString("level") == "warn" || c.optString("level") == "error") hud.notice(t) else hud.info(t)
                }
                settingsScreen?.update(null)
                refreshSettingsControls()
            }
        }
    }

    override fun onSetControl(c: JSONObject) {
        val key = c.optString("key")
        // only the newest value of a setting reaches the scanner (changes can come faster
        // than the USB scanner takes them)
        synchronized(pendingControls) {
            val queued = pendingControls.containsKey(key)
            pendingControls[key] = c
            if (queued) return
        }
        controlExec.execute {
            val cc = synchronized(pendingControls) { pendingControls.remove(key) } ?: return@execute
            try {
                if (cc.optBoolean("forget", false)) {
                    keeper.forget(if (key == "*") null else key)
                } else {
                    val value: Int? = if (cc.isNull("value")) null else cc.optDouble("value").toInt()
                    val auto: Boolean? = if (cc.isNull("auto")) null else cc.optBoolean("auto")
                    keeper.set(key, value, auto, lock = cc.optBoolean("lock", true))
                }
            } catch (_: Exception) {
            }
            // one report once the changes waiting are all in (not one per change)
            val more = synchronized(pendingControls) { pendingControls.isNotEmpty() }
            if (!more) sendReport(keeper.report(force = false))
        }
    }

    override fun onScanAck(scan: String, index: Int) {
        val sd = sender
        if (sd != null && sd.scanId == scan) sd.ack(index)
    }

    /** A phone scan built on the PC: its 3D model for the viewer. */
    override fun onPoints(meta: JSONObject, data: ByteArray) {
        val sc = scans.get(meta.optString("scan")) ?: return
        scanExec.execute {
            try {
                PointCloud.parse(data)                     // (a damaged one is not kept)
                val tmp = File(sc.cloudFile.path + ".part")
                tmp.writeBytes(data)
                tmp.renameTo(sc.cloudFile)
                sc.progress = 1f
                sc.setState(PhoneScan.READY, "Built on the PC")
                ui.post {
                    hud.info("3D model ready: ${sc.name} · open it in Scans")
                    refreshScans()
                }
                sendScansList()
            } catch (_: Exception) {
            }
        }
    }

    override fun onCloud(info: JSONObject) {
        val url = info.optString("url")
        if (url.startsWith("https://") || url.startsWith("http://")) prefs.cloudUrl = url
        ui.post { refreshScans() }
    }

    // ================================================================ scans made on the phone alone
    /** The phone's own scans for the PC (it offers to build them). */
    private fun sendScansList() {
        if (!link.isLinked || "phone_scans" !in link.pcFeatures) return
        val arr = JSONArray()
        for (sc in scans.list()) {
            if (sc.state == PhoneScan.SCANNING) continue
            arr.put(JSONObject().put("id", sc.id).put("name", sc.name).put("views", sc.views).put("state", sc.state)
                .put("created", sc.created).put("built", sc.hasResult))
        }
        link.send(Proto.SCANS, JSONObject().put("scans", arr))
    }

    /** To the PC, which builds it and sends the 3D model back (one scan after another). */
    private fun sendToPc(sc: PhoneScan) {
        if (!link.isLinked || "phone_scans" !in link.pcFeatures) {
            toast("Link to the PC first (IQScanner 1.1.8 or newer)")
            return
        }
        if (sc.id in sendQueue || sender?.scanId == sc.id) return
        sendQueue.add(sc.id)
        sc.message = "Waiting to be sent"
        refreshScans()
        scanExec.execute {
            sendQueue.remove(sc.id)
            val fresh = scans.get(sc.id) ?: return@execute
            val sd = ScanSender(fresh, { kind, meta, blob -> link.send(kind, meta, blob) }, { link.isLinked },
                { ui.post { refreshScans() } })
            sender = sd
            try {
                sd.run()
            } finally {
                sender = null
                sendScansList()
                ui.post { refreshScans() }
            }
        }
    }

    private fun setUsage(u: CloudUsage) {
        cloudUsage = u
        prefs.usage = u.toJson().toString()
        ui.post { refreshUi() }
    }

    /** Without the PC: the figures the PC left in the cloud (at most every 10 minutes). */
    private fun askUsage() {
        val now = SystemClock.uptimeMillis()
        if (usageAskedMs != 0L && now - usageAskedMs < 600_000L) return
        val api = cloudApi() ?: return
        usageAskedMs = now
        try {
            scanExec.execute {
                try {
                    api.usage()?.let { setUsage(it) }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun cloudApi(): CloudApi? {
        val url = prefs.cloudUrl
        val key = prefs.pairing?.key ?: return null
        if (url.isEmpty()) return null
        return CloudApi(url, Proto.cloudKey(key))
    }

    /** Built in the user's cloud from this phone (no PC needed); the 3D model comes back here. */
    private fun buildInCloud(sc: PhoneScan) {
        val api = cloudApi()
        if (api == null) {
            AlertDialog.Builder(this).setTitle("Cloud not set up on this phone")
                .setMessage("Link this phone to IQScanner on the PC once (same Wi-Fi): it then gives the phone its " +
                    "way into the cloud, and scans made without the PC can be built here.")
                .setPositiveButton("OK", null).show()
            return
        }
        if (cloudJob != null) {
            toast("A cloud build is running: this one follows")
        }
        sc.message = "Waiting for the cloud"
        refreshScans()
        showPhoneBuild(sc)
        scanExec.execute {
            val fresh = scans.get(sc.id) ?: return@execute
            val job = CloudBuild(api, fresh, { ui.post { refreshScans(); showPhoneBuild(fresh) } }, refine = prefs.refine)
            cloudJob = job
            try {
                job.run()
            } finally {
                cloudJob = null
                sendScansList()
                ui.post {
                    refreshScans()
                    showPhoneBuild(fresh)
                    if (fresh.state == PhoneScan.READY) hud.info("3D model ready: ${fresh.name} · open it in Scans")
                }
            }
        }
    }

    /** Cloud builds that were going on when the app closed go on. */
    private fun resumeCloudBuilds() {
        val api = cloudApi() ?: return
        for (sc in scans.list()) {
            if ((sc.state == PhoneScan.UPLOADING || sc.state == PhoneScan.BUILDING) && sc.cloudId.isNotEmpty() &&
                cloudJob == null) {
                scanExec.execute {
                    val fresh = scans.get(sc.id) ?: return@execute
                    if (fresh.state != PhoneScan.UPLOADING && fresh.state != PhoneScan.BUILDING) return@execute
                    val job = CloudBuild(api, fresh, { ui.post { refreshScans() } }, refine = prefs.refine)
                    cloudJob = job
                    try {
                        job.run()
                    } finally {
                        cloudJob = null
                        ui.post { refreshScans() }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ the Scans list
    private fun openScans() {
        if (scansPanel == null) {
            val box = FrameLayout(this).apply {
                setBackgroundColor(Color.argb(235, 11, 13, 16))
                isClickable = true
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(12), dp(18), dp(12))
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_cube)
                imageTintList = ColorStateList.valueOf(getColor(R.color.accent2))
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            })
            head.addView(TextView(this).apply {
                text = getString(R.string.scans)
                textSize = 16f
                setTextColor(getColor(R.color.text))
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
                    it.marginStart = dp(10)
                }
            })
            head.addView(ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(getColor(R.color.muted))
                setBackgroundResource(R.drawable.icon_btn_bg)
                contentDescription = "Close"
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                setOnClickListener { closeScans() }
            })
            col.addView(head)
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(android.widget.ScrollView(this).apply {
                addView(list)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).also {
                    it.topMargin = dp(8)
                }
            })
            box.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
            root.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
            scansPanel = box
            scansList = list
        }
        refreshScans()
    }

    private fun closeScans() {
        scansPanel?.let { root.removeView(it) }
        scansPanel = null
        scansList = null
    }

    /** The list again (any thread posts here: called often while a scan goes up). */
    private fun refreshScans() {
        val list = scansList ?: return
        list.removeAllViews()
        val all = scans.list().filter { it.state != PhoneScan.SCANNING }
        if (all.isEmpty()) {
            list.addView(label("No scans on this phone yet.\n\nWithout a PC at hand, plug in the scanner and press " +
                "Start: the scan is kept here. Then build it in the cloud, or send it to the PC when you are back.",
                14f, R.color.muted).also { it.setPadding(0, dp(16), 0, 0) })
            return
        }
        val cloud = prefs.cloudUrl.isNotEmpty() && prefs.pairing != null
        val pcOk = link.isLinked && "phone_scans" in link.pcFeatures
        for (sc in all) list.addView(scanRow(sc, cloud, pcOk))
        if (!cloud) list.addView(label("To build scans in the cloud from this phone, link it to IQScanner on the PC " +
            "once.", 12f, R.color.faint).also { it.setPadding(0, dp(10), 0, 0) })
    }

    private fun scanRow(sc: PhoneScan, cloud: Boolean, pcOk: Boolean): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card_bg)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(8) }
        }
        card.addView(label(sc.name, 15f, R.color.text).also {
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        val mb = sc.sizeBytes() / 1e6
        card.addView(label("${sc.views} segments  ·  ${"%.0f".format(mb)} MB  ·  ${sc.whenText()}", 12f, R.color.muted))
        val busy = sc.state in listOf(PhoneScan.SENDING, PhoneScan.UPLOADING, PhoneScan.BUILDING) ||
            sc.message == "Waiting to be sent" || sc.message == "Waiting for the cloud"
        val stateText = when (sc.state) {
            PhoneScan.READY -> "3D model ready" + if (sc.message.isNotEmpty()) " · ${sc.message.lowercase()}" else ""
            PhoneScan.ERROR -> sc.message.ifEmpty { "The build failed" }
            PhoneScan.SENT -> sc.message.ifEmpty { "On the PC" }
            PhoneScan.SAVED -> sc.message.ifEmpty { "Not built yet" }
            else -> sc.message
        }
        if (stateText.isNotEmpty()) card.addView(label(stateText, 12.5f, when (sc.state) {
            PhoneScan.READY -> R.color.success
            PhoneScan.ERROR -> R.color.danger
            else -> R.color.accent2
        }).also { it.setPadding(0, dp(4), 0, 0) })
        if (busy && sc.state != PhoneScan.SAVED) {
            card.addView(android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = (sc.progress.coerceIn(0f, 1f) * 1000).toInt()
                isIndeterminate = sc.progress <= 0f
                progressTintList = ColorStateList.valueOf(getColor(R.color.accent))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).also {
                    it.topMargin = dp(6)
                }
            })
        }
        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        fun add(text: String, style: Int, action: () -> Unit) {
            btns.addView(Button(this, null, 0, style).apply {
                this.text = text
                textSize = 13f
                isAllCaps = false
                setOnClickListener { action() }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginEnd = dp(8) }
            })
        }
        if (sc.hasResult) add("Open 3D", R.style.Btn_Primary) { openViewer(sc) }
        if (sc.hasResult) add("Export PLY", R.style.Btn) { exportPly(sc) }
        if (!busy) {
            val canBuild = sc.state in listOf(PhoneScan.SAVED, PhoneScan.ERROR, PhoneScan.SENT, PhoneScan.READY)
            if (canBuild && cloud && !sc.hasResult) add("Build in the cloud", R.style.Btn_Primary) { buildInCloud(sc) }
            if (canBuild && pcOk && !sc.hasResult) {
                add(if (sc.state == PhoneScan.SENT) "Send again" else "Send to PC", R.style.Btn) { sendToPc(sc) }
            }
            add("Delete", R.style.Btn) {
                confirm("Delete this scan?", "${sc.name} (${sc.views} segments) is deleted from this phone.", "Delete") {
                    scans.delete(sc.id)
                    sendScansList()
                    refreshScans()
                }
            }
        }
        if (btns.childCount > 0) card.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(btns)
        })
        return card
    }

    // ------------------------------------------------------------ the 3D viewer
    // ================================================================ PLY export
    /** The scan whose PLY is being saved (Android's file picker is open for it). */
    private var exportScan: PhoneScan? = null

    /**
     * "Export PLY" (1.1.9.3): Android's own file picker (Files, Downloads, Drive, ...) asks
     * where; the model is written there as a binary PLY (PlyExport).  No storage
     * permission is needed: the picker hands over that one file.
     */
    private fun exportPly(sc: PhoneScan) {
        if (!sc.hasResult) {
            toast("This scan has no 3D model yet")
            return
        }
        exportScan = sc
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, PlyExport.fileName(sc.name))
        }
        try {
            startActivityForResult(i, REQ_EXPORT)
        } catch (_: Exception) {
            exportScan = null
            toast("This phone has no app to save files with")
        }
    }

    @Deprecated("Activity result (the file picker)")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_EXPORT) return
        val sc = exportScan
        exportScan = null
        val uri = data?.data
        if (resultCode != RESULT_OK || sc == null || uri == null) return
        toast("Saving the PLY…")
        scanExec.execute {
            val msg = try {
                val bytes = sc.cloudFile.readBytes()
                val n = contentResolver.openOutputStream(uri, "w")?.use { out ->
                    java.io.BufferedOutputStream(out, 1 shl 16).use { b ->
                        PlyExport.write(bytes, b, "IQScanner Link\n${sc.name}\n${sc.views} segments")
                    }
                } ?: throw IllegalStateException("the file could not be opened")
                "Saved: ${"%,d".format(n)} points"
            } catch (e: OutOfMemoryError) {
                "The 3D model is too large to save on this phone"
            } catch (e: Exception) {
                "The PLY could not be saved: ${e.message ?: "error"}"
            }
            ui.post { toast(msg) }
        }
    }

    private fun openViewer(sc: PhoneScan) {
        val pc = try {
            PointCloud.parse(sc.cloudFile.readBytes())
        } catch (e: Exception) {
            toast("The 3D model could not be opened: ${e.message}")
            return
        } catch (e: OutOfMemoryError) {
            toast("The 3D model is too large for this phone")
            return
        }
        closeViewer()
        val box = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(11, 13, 16))
            isClickable = true
        }
        val gl = PointCloudView(this)
        box.addView(gl, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(10), dp(10))
            setBackgroundColor(Color.argb(150, 11, 13, 16))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(label(sc.name, 15f, R.color.text).also {
            it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        texts.addView(label("${"%,d".format(pc.count)} points  ·  ${getString(R.string.viewer_hint)}", 11.5f,
            R.color.muted))
        bar.addView(texts)
        bar.addView(Button(this, null, 0, R.style.Btn).apply {
            text = "Export PLY"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginEnd = dp(8) }
            setOnClickListener { exportPly(sc) }
        })
        bar.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(getColor(R.color.text))
            setBackgroundResource(R.drawable.icon_btn_bg)
            contentDescription = "Close"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { closeViewer() }
        })
        box.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        root.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        viewerBox = box
        viewerGl = gl
        gl.show(pc)
    }

    private fun closeViewer() {
        viewerGl?.onPause()
        viewerBox?.let { root.removeView(it) }
        viewerBox = null
        viewerGl = null
    }

    override fun onBuild(b: JSONObject) {
        val steps = b.optJSONObject("steps") ?: return
        val rows = ArrayList<Triple<String, String, String>>()          // state, label, detail
        var done = false
        var failed = false
        for ((key, label) in BUILD_STEPS) {
            val arr = steps.optJSONArray(key) ?: continue
            val st = arr.optString(0)
            if (st == "error") failed = true
            if (key == "load" && st == "ok") done = true
            val txt = arr.optString(1)
            val detail = if ((st == "busy" || st == "error" || st == "skip") && txt.isNotEmpty() && txt != label) txt else ""
            rows.add(Triple(st, label, detail))
        }
        buildHideAt = if (done || failed) SystemClock.uptimeMillis() + 8000 else 0L
        pcBuildHeard = true
        ui.post {
            buildWhere = "pc"
            if (buildOver && !done && !failed) {          // a new build: its card shows (folded as left)
                buildOver = false
                buildHidden = false
            }
            if (done || failed) {
                buildOver = true
                buildHidden = false                        // the result shows, also when the card was hidden
            }
            buildRowsNow = rows
            buildDoneNow = done
            buildFailedNow = failed
            if (!buildHidden) showBuildRows(rows, done)
            if (buildHideAt > 0) ui.postDelayed({
                if (buildHideAt in 1..SystemClock.uptimeMillis()) buildCard.visibility = View.GONE
            }, 8200)
        }
    }

    override fun onViewAck(index: Int, total: Int) {
        if (total >= 0) {
            pcViews = total
            hud.views = total
        }
    }

    // ================================================================ screen
    private fun startOrPause() {
        if (link.isLinked && offline == null) {
            link.command(if (scanning) "pause" else "start")
            return
        }
        // no PC: the scan is made on the phone and kept here (Scans: to the PC later, or the cloud)
        if (scanner.state != ScannerSource.State.LIVE) {
            toast("Plug in the scanner first")
            return
        }
        if (offline == null) {
            newScan()
            offline = scans.create()
            hud.roomWanted = false                         // (no PC to find the room: the phone's own grid)
            hud.info("Scanning on the phone: the scan is kept here")
        }
        scanning = !scanning
        hud.scanning = scanning
        refreshUi()
    }

    /** The phone scan is done: kept as saved (Scans: build it in the cloud, or send it to the PC). */
    private fun finishOffline(open: Boolean, then: ((PhoneScan) -> Unit)? = null) {
        val off = offline ?: return
        offline = null
        scanning = false
        hud.scanning = false
        viewExec.execute {                     // after the views still being written
            if (off.views == 0) {
                scans.delete(off.id)
            } else {
                off.setState(PhoneScan.SAVED)
                if (then == null) ui.post { hud.info("Scan saved on the phone · ${off.views} segments") }
            }
            sendScansList()
            ui.post {
                newScan()
                refreshUi()
                if (open && off.views > 0) openScans()
                if (off.views > 0) then?.invoke(off)
            }
        }
    }

    /**
     * Build 3D with no PC (1.1.9.3): the scan is saved and built in IQScanner Cloud right
     * away, its steps on the main screen's build card from the first moment, the model
     * back on this phone.  Up to 1.1.9.2 this button only saved the scan ("Save scan"):
     * building needed a trip to Scans, and no cloud meant no build at all without the PC.
     */
    private fun buildOffline(off: PhoneScan) {
        if (cloudApi() == null) {
            AlertDialog.Builder(this).setTitle("Build without the PC")
                .setMessage("Building on the go uses IQScanner Cloud. It needs to be set up once: on the PC, " +
                    "set up IQScanner Cloud, then link this phone to the PC once (the same Wi-Fi). After that, " +
                    "Build 3D builds here with no PC.\n\nThis scan is kept on the phone: build it from Scans " +
                    "later, or send it to the PC.")
                .setPositiveButton("Save scan") { _, _ -> finishOffline(open = true) }
                .setNegativeButton("Keep scanning", null)
                .show()
            return
        }
        AlertDialog.Builder(this).setTitle("Build the 3D model?")
            .setMessage("IQScanner Cloud builds it from the ${off.views} scanned segments, with no PC. The steps " +
                "show here, and the 3D model comes back to this phone.")
            .setPositiveButton("Build 3D") { _, _ ->
                phoneBuildId = off.id
                showBuildStart("phone", PhoneBuildCard.STEPS.map { it.second }, "${off.views} segments")
                finishOffline(open = false) { saved -> buildInCloud(saved) }
            }
            .setNeutralButton("Just save") { _, _ -> finishOffline(open = true) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The build card at once, its first step running (before the first word from the PC or the cloud). */
    private fun showBuildStart(where: String, labels: List<String>, detail: String) {
        buildWhere = where
        pcBuildHeard = false
        buildOver = false
        buildHidden = false
        buildHideAt = 0L
        val rows = labels.mapIndexed { i, l -> Triple(if (i == 0) "busy" else "todo", l, if (i == 0) detail else "") }
        buildRowsNow = rows
        buildDoneNow = false
        buildFailedNow = false
        showBuildRows(rows, false)
    }

    /** The card for the phone scan built in the cloud (buildWhere "phone"), from its state now. */
    private fun showPhoneBuild(sc: PhoneScan) {
        if (buildWhere != "phone" || phoneBuildId != sc.id) return
        val rows = PhoneBuildCard.rows(sc.state, sc.message, sc.views, sc.uploaded, saving = false)
        val done = sc.state == PhoneScan.READY && sc.hasResult
        val failed = sc.state == PhoneScan.ERROR
        buildRowsNow = rows
        buildDoneNow = done
        buildFailedNow = failed
        if (done || failed) {
            buildOver = true
            buildHidden = false
            buildHideAt = SystemClock.uptimeMillis() + 15000
            ui.postDelayed({
                if (buildHideAt in 1..SystemClock.uptimeMillis()) buildCard.visibility = View.GONE
            }, 15200)
        }
        if (!buildHidden) showBuildRows(rows, done)
    }

    private fun discardOffline() {
        val off = offline ?: return
        offline = null
        scanning = false
        viewExec.execute {
            scans.delete(off.id)
            ui.post {
                newScan()
                hud.info("Started over: the scanned segments were deleted")
                refreshUi()
            }
        }
    }

    private fun refreshUi() {
        val perm = hasPermission()
        val pairing = prefs.pairing
        val st = scanner.state
        val live = st == ScannerSource.State.LIVE
        val linked = link.isLinked
        val pairingOpen = pairView.visibility == View.VISIBLE
        // the centre card: what is needed before scanning (linking is the panel's button:
        // never a card over the scanner's live view)
        when {
            pairingOpen -> setVisible(card, false)
            !perm -> showCard(R.drawable.ic_shield, R.color.accent2, "Welcome to IQScanner Link",
                "Stream your 3D scanner to IQScanner on your PC. Android asks once, in its own words, for " +
                    "access to USB scanners: tap Allow.", "Allow access") {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_PERMISSION)
            }
            refusedReason.isNotEmpty() -> showCard(R.drawable.ic_error, R.color.danger, "Scanner refused", refusedReason,
                "OK") {
                refusedReason = ""
                refreshUi()
            }
            st == ScannerSource.State.NONE -> showCard(R.drawable.ic_usb, R.color.accent2, "Plug in your 3D scanner",
                "Connect the scanner to this phone's USB-C port. It opens by itself.", null, null)
            st == ScannerSource.State.ASKING || st == ScannerSource.State.OPENING -> showCard(R.drawable.ic_usb,
                R.color.accent2, "Opening the scanner…", "If Android asks, allow IQScanner Link and tick \u201cAlways\u201d: " +
                    "it won't ask again for this scanner.",
                null, null)
            st == ScannerSource.State.REFUSED || st == ScannerSource.State.ERROR -> showCard(R.drawable.ic_error,
                R.color.danger, "Scanner problem",
                if (st == ScannerSource.State.REFUSED) "This scanner is not the one registered to this phone."
                else "The scanner could not start. Unplug it and plug it in again.", null, null)
            else -> setVisible(card, false)
        }
        // the link button: until linked
        setVisible(btnLink, !linked && !pairingOpen)
        if (!linked) {
            val first = pairing == null
            setText(btnLink, getString(if (first) R.string.link_pc else R.string.link_again))
            if (btnLink.tag != first) {
                btnLink.tag = first
                btnLink.setBackgroundResource(if (first) R.drawable.btn_primary_bg else R.drawable.btn_secondary_bg)
                val col = if (first) Color.WHITE else getColor(R.color.text)
                btnLink.setTextColor(col)
                btnLink.compoundDrawableTintList = ColorStateList.valueOf(col)
            }
        }
        val off = offline
        // (the PC is optional: its absence is said calmly, never as a fault)
        hud.linkHint = when {
            linked || off != null -> ""
            pairing == null -> "Start scans on the phone  ·  linking a PC is optional"
            link.state == LinkClient.State.UNPAIRED && link.detail.isNotEmpty() -> link.detail
            else -> "Scans stay on this phone  ·  ${pairing.pcName} links when it is on"
        }
        // STATUS
        when (link.state) {
            LinkClient.State.LINKED -> row(statusPcIcon, statusPc, "ok",
                "${link.pcName} · ${"%.0f".format(link.liveFps)} fps")
            LinkClient.State.CONNECTING -> row(statusPcIcon, statusPc, "busy", "Connecting to ${pairing?.pcName ?: "the PC"}…")
            LinkClient.State.SEARCHING -> row(statusPcIcon, statusPc, "idle", "Not connected · optional")
            LinkClient.State.UNPAIRED -> row(statusPcIcon, statusPc, "idle", "Not linked · optional")
        }
        val cu = cloudUsage
        setVisible(rowCloud, cu != null)
        if (cu != null) {
            val old = System.currentTimeMillis() - cu.t > 3_600_000L
            setText(statusCloud, cu.text() + if (old && !linked) " · " + android.text.format.DateFormat
                .getTimeFormat(this).format(java.util.Date(cu.t)) else "")
        }
        if (!linked) askUsage()
        val sid = scanner.id
        when (st) {
            ScannerSource.State.LIVE -> row(statusScannerIcon, statusScanner, "ok",
                "${sid?.name ?: "Scanner"} · ${scanner.width}×${scanner.height}")
            ScannerSource.State.NONE -> row(statusScannerIcon, statusScanner, "warn", "Plug in your scanner")
            ScannerSource.State.ASKING, ScannerSource.State.OPENING -> row(statusScannerIcon, statusScanner, "busy", "Opening…")
            else -> row(statusScannerIcon, statusScanner, "error", "Unplug it and plug it in again")
        }
        val tr = tracker
        when {
            !live || tr == null -> row(statusTrackIcon, statusTrack, "idle", "Waiting for the scanner")
            tr.state == VisualTracker.State.TRACKING -> row(statusTrackIcon, statusTrack, "ok", "Following the scanner")
            tr.state == VisualTracker.State.LOST -> row(statusTrackIcon, statusTrack, "error", tr.reason.ifEmpty { "Lost" })
            else -> row(statusTrackIcon, statusTrack, "busy", "Point at a place with detail")
        }
        // SCAN
        val guided = aim.guided
        setText(scanMode, if (guided) getString(R.string.aim_assist) else getString(R.string.free))
        scanMode.setTextColor(getColor(if (guided) R.color.aim else R.color.cover))
        scanMode.setBackgroundResource(if (guided) R.drawable.chip_bg else R.drawable.chip_free_bg)
        val views = off?.views ?: pcViews
        setText(tileViews, "$views")
        setText(tileTargets, if (guided && aim.targets.isNotEmpty()) "${aim.targetsDone()}/${aim.targets.size}" else "–")
        setText(tileStream, if (linked && !liveToPc) "OFF" else if (linked && live) "%.0f".format(link.liveFps) else "–")
        setVisible(rowStream, linked)
        if (swStream.isChecked != liveToPc) swStream.isChecked = liveToPc
        setText(btnScan, if (scanning) "Pause" else if (views > 0) "Continue" else getString(R.string.start))
        if (btnScan.tag != scanning) {
            btnScan.tag = scanning
            btnScan.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (scanning) R.drawable.ic_pause_s else R.drawable.ic_play_s, 0, 0, 0)
        }
        setEnabled(btnScan, live)                          // (not linked: a scan on the phone alone)
        setEnabled(btnView, live && scanning && (linked || off != null))
        setVisible(btnSpot, guided)
        setEnabled(btnSpot, live && (linked || off != null))
        setEnabled(btnRescan, if (off != null) off.views > 0 else linked && pcViews > 0)
        setText(btnBuild, getString(R.string.build_3d))
        setEnabled(btnBuild, if (off != null) off.views >= 2 && !scanning else linked && pcViews >= 2 && !scanning)
        hud.scanning = scanning
        hud.live = live
        hud.canStart = linked || live
    }

    /** A status row: icon and colour by state (ok, busy, warn, error, idle) and its text. */
    private fun row(icon: ImageView, text: TextView, state: String, value: String) {
        val (res, color) = when (state) {
            "ok" -> R.drawable.ic_check to R.color.success
            "busy" -> R.drawable.ic_busy to R.color.accent2
            "warn" -> R.drawable.ic_warn to R.color.warning
            "error" -> R.drawable.ic_error to R.color.danger
            else -> R.drawable.ic_pending to R.color.faint
        }
        if (icon.tag != state) {
            icon.tag = state
            icon.setImageResource(res)
            icon.imageTintList = ColorStateList.valueOf(getColor(color))
        }
        setText(text, value)
    }

    private fun showBuildRows(rows: List<Triple<String, String, String>>, done: Boolean) {
        buildRows.removeAllViews()
        for ((st, label, detail) in rows) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(0, dp(3), 0, dp(3))
            }
            val (res, color) = when (st) {
                "ok" -> R.drawable.ic_check to R.color.success
                "busy" -> R.drawable.ic_busy to R.color.accent2
                "error" -> R.drawable.ic_error to R.color.danger
                "skip" -> R.drawable.ic_skip to R.color.faint
                else -> R.drawable.ic_pending to R.color.faint
            }
            line.addView(ImageView(this).apply {
                setImageResource(res)
                imageTintList = ColorStateList.valueOf(getColor(color))
                layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).also { it.topMargin = dp(1) }
            })
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also {
                    it.marginStart = dp(8)
                }
            }
            texts.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(getColor(if (st == "todo" || st == "skip" || st.isEmpty()) R.color.muted else R.color.text))
                if (st == "busy") typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            if (detail.isNotEmpty()) texts.addView(TextView(this).apply {
                text = detail
                textSize = 11f
                setTextColor(getColor(if (st == "error") R.color.danger else R.color.muted))
            })
            line.addView(texts)
            buildRows.addView(line)
        }
        buildNote.visibility = if (done) View.VISIBLE else View.GONE
        buildNote.text = if (buildWhere == "phone") "3D model ready on this phone · tap to open it" else "3D model ready on the PC"
        applyBuildFold()
        buildCard.visibility = View.VISIBLE
    }

    /**
     * The build card open (every step) or folded to one line: the step it is at.  The
     * choice is kept for the next builds (it never has to cover the view again).
     */
    private fun applyBuildFold() {
        val folded = prefs.buildFolded
        setVisible(buildBody, !folded)
        buildFold.setImageResource(if (folded) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
        buildFold.contentDescription = getString(if (folded) R.string.build_unfold else R.string.build_fold)
        setText(buildTitle, if (folded) buildSummary() else getString(R.string.building_title))
        buildTitle.setTextColor(getColor(when {
            folded && buildFailedNow -> R.color.danger
            folded && buildDoneNow -> R.color.success
            else -> R.color.muted
        }))
        val tlp = buildTitle.layoutParams as LinearLayout.LayoutParams
        val want = if (folded) ViewGroup.LayoutParams.WRAP_CONTENT else 0
        if (tlp.width != want) {
            tlp.width = want
            tlp.weight = if (folded) 0f else 1f
            buildTitle.layoutParams = tlp
        }
        buildTitle.maxWidth = if (folded) dp(300) else Int.MAX_VALUE
        fitCards()
    }

    /** The build in one line: the step it is at (n of all), or how it ended. */
    private fun buildSummary(): String {
        val rows = buildRowsNow
        if (buildDoneNow) return if (buildWhere == "phone") "3D MODEL READY ON THIS PHONE" else "3D MODEL READY ON THE PC"
        val bad = rows.indexOfFirst { it.first == "error" }
        if (bad >= 0) return "BUILD STOPPED  ·  ${rows[bad].second.uppercase()}"
        var at = rows.indexOfFirst { it.first == "busy" }
        if (at < 0) at = rows.indexOfLast { it.first == "ok" }
        if (at < 0) return getString(R.string.building_title)
        return "BUILDING 3D  ·  ${rows[at].second.uppercase()}  ${at + 1}/${rows.size}"
    }

    private fun showCard(icon: Int, tint: Int, title: String, text: String, button: String?, action: (() -> Unit)?) {
        setVisible(card, true)
        if (cardIcon.tag != icon) {
            cardIcon.tag = icon
            cardIcon.setImageResource(icon)
            cardIcon.imageTintList = ColorStateList.valueOf(getColor(tint))
        }
        setText(cardTitle, title)
        setText(cardText, text)
        if (button != null && action != null) {
            setVisible(cardButton, true)
            setText(cardButton, button)
            cardButton.setOnClickListener { action() }
        } else {
            setVisible(cardButton, false)
        }
    }

    /** Change a text only when it differs: every change makes the screen lay out again. */
    private fun setText(v: TextView, t: CharSequence) {
        if (v.text?.toString() != t.toString()) v.text = t
    }

    private fun setVisible(v: View, on: Boolean) {
        val want = if (on) View.VISIBLE else View.GONE
        if (v.visibility != want) v.visibility = want
    }

    private fun setEnabled(v: View, on: Boolean) {
        if (v.isEnabled != on) {
            v.isEnabled = on
            v.alpha = if (on) 1f else 0.55f
        }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun confirm(title: String, msg: String, yes: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title).setMessage(msg)
            .setPositiveButton(yes) { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The scan settings: they follow the PC (read-only here). */
    // ================================================================ settings (1.1.9)
    /** The phone's own settings: the scanner's settings and the scan options, PC or not. */
    private fun openSettings() {
        if (settingsScreen != null) return
        val s = SettingsScreen(this, settingsHost)
        settingsScreen = s
        root.addView(s.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        refreshSettingsControls()
        settingsTick()
    }

    private fun closeSettings() {
        settingsScreen?.let { root.removeView(it.view) }
        settingsScreen = null
    }

    private fun refreshSettingsControls() {
        val s = settingsScreen ?: return
        settingsHost.readControls { list -> if (settingsScreen === s) s.update(list) }
    }

    private fun settingsTick() {
        ui.postDelayed({
            if (settingsScreen == null) return@postDelayed
            refreshSettingsControls()
            settingsTick()
        }, 1000)
    }

    private val settingsHost = object : SettingsHost {
        override val linked: Boolean get() = link.isLinked
        override val pcName: String get() = link.pcName.ifEmpty { "the PC" }
        override val locking: Boolean get() = lockBusy

        override fun readControls(done: (List<ControlItem>?) -> Unit) {
            try {
                controlExec.execute {
                    val list = if (keeper.isOpen) keeper.items() else null
                    ui.post { done(list) }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
            }
        }

        // while linked the PC keeps the settings: a change goes through it (else it would put
        // its own value back); on the phone alone it is kept here
        override fun setControl(key: String, value: Int?, auto: Boolean?) {
            if (link.isLinked) {
                link.command("set_control", JSONObject().put("key", key)
                    .put("value", value ?: JSONObject.NULL).put("auto", auto ?: JSONObject.NULL))
                return
            }
            synchronized(pendingControls) {
                val queued = pendingControls.containsKey(key)
                pendingControls[key] = JSONObject().put("key", key).put("value", value ?: JSONObject.NULL)
                    .put("auto", auto ?: JSONObject.NULL)
                if (queued) return
            }
            controlExec.execute {
                val cc = synchronized(pendingControls) { pendingControls.remove(key) } ?: return@execute
                try {
                    keeper.set(key, if (cc.isNull("value")) null else cc.optInt("value"),
                        if (cc.isNull("auto")) null else cc.optBoolean("auto"))
                } catch (_: Exception) {
                }
            }
        }

        override fun resetControl(key: String) {
            if (link.isLinked) {
                link.command("reset_control", JSONObject().put("key", key))
                return
            }
            controlExec.execute {
                try {
                    keeper.reset(key)
                } catch (_: Exception) {
                }
                ui.post { refreshSettingsControls() }
            }
        }

        override fun lockNow() {
            if (lockBusy) return
            lockBusy = true
            if (link.isLinked) {
                link.command("lock_now")
                ui.postDelayed({ lockBusy = false }, 30000)        // (the PC answers well before)
                return
            }
            controlExec.execute {
                val (done, kept) = try {
                    keeper.lockNow({ centerLight() }, { ms -> Thread.sleep(ms) })
                } catch (_: Exception) {
                    emptyList<String>() to emptyList()
                }
                ui.post {
                    lockBusy = false
                    val names = { k: List<String> -> k.joinToString(", ") { SettingsScreen.LABELS[it]?.lowercase() ?: it } }
                    when {
                        done.isNotEmpty() && kept.isEmpty() ->
                            hud.info("Locked: ${names(done)}", "They stay as they are now for the whole scan")
                        done.isNotEmpty() -> hud.notice("Locked: ${names(done)} · ${names(kept)} stayed automatic")
                        kept.isNotEmpty() -> hud.notice("The ${names(kept)} stayed automatic: set it by hand instead")
                        else -> hud.info("Nothing to lock", "This scanner has no automatic settings")
                    }
                    refreshSettingsControls()
                }
            }
        }

        override fun unlockAuto() {
            if (link.isLinked) {
                lockBusy = true
                link.command("unlock_controls")
                ui.postDelayed({ lockBusy = false }, 15000)
                return
            }
            controlExec.execute {
                val done = try { keeper.unlockAuto() } catch (_: Exception) { emptyList() }
                ui.post {
                    if (done.isNotEmpty()) hud.info("Automatic again", "The scanner adjusts its settings by itself")
                    refreshSettingsControls()
                }
            }
        }

        override fun options(): ScanOptions = ScanOptions(aim.guided, aim.overlapTrigger, hud.gridOn, aim.distanceOn,
            prefs.sounds, sounds?.routeText() ?: "", liveToPc, prefs.refine, aim.movingOn)

        override fun setOption(name: String, value: Any) {
            when (name) {
                "guided" -> {
                    aim.guided = value as Boolean
                    prefs.guided = aim.guided
                    if (link.isLinked) link.command("set", JSONObject().put("aim_assist", aim.guided))
                }
                "overlap" -> {
                    aim.overlapTrigger = (value as Double).coerceIn(0.4, 0.9)
                    prefs.overlap = aim.overlapTrigger
                    if (link.isLinked) link.command("set", JSONObject().put("overlap_trigger", aim.overlapTrigger))
                }
                "grid" -> {
                    hud.gridOn = value as Boolean
                    prefs.grid = hud.gridOn
                    if (link.isLinked) link.command("set", JSONObject().put("grid", hud.gridOn))
                }
                "closer" -> {
                    aim.distanceOn = value as Boolean
                    prefs.closer = aim.distanceOn
                }
                "moving" -> {
                    aim.movingOn = value as Boolean
                    prefs.moving = aim.movingOn
                }
                "sounds" -> {
                    prefs.sounds = value as Boolean
                    sounds?.enabled = prefs.sounds
                    if (prefs.sounds) sounds?.play(SoundSynth.Kind.CONFIRM)
                }
                "refine" -> prefs.refine = value as Boolean
                "live" -> {
                    swStream.isChecked = value as Boolean             // (the switch in the panel does the rest)
                }
            }
            settingsScreen?.refreshOptions()
            refreshUi()
        }

        override fun closeSettings() = this@MainActivity.closeSettings()

        override val lines: List<Int> get() = scanner.lines
        override val maxLines: Int get() = prefs.maxLines

        override fun setMaxLines(v: Int) {
            prefs.maxLines = v
            // (always: up to 1.1.9.2 the same choice again did nothing, whatever ran)
            scanner.reopen()
            hud.info("Resolution: ${Pick.label(v)}", "The scanner opens again at it")
            refreshSettingsControls()
        }

        override val running: String
            get() = if (scanner.state == ScannerSource.State.LIVE && scanner.width > 0)
                "${scanner.width} × ${scanner.height}" + (if (scanner.fps > 0.5f) " · ${scanner.fps.roundToInt()} fps" else "")
            else ""

        override val resolutionNote: String get() = scanner.note
    }

    /** The light of the middle of the newest live picture (for 'Lock now' on the phone alone). */
    private fun centerLight(): Double? {
        val got = ArrayList<Double>(3)
        var seq = 0L
        var buf: IntArray? = null
        val until = SystemClock.uptimeMillis() + 1500
        while (got.size < 3 && SystemClock.uptimeMillis() < until) {
            val s = scanner.frames.newerSmall(seq, buf, 400) ?: continue
            seq = s.seq
            buf = s.argb
            got.add(Pixels.centerLight(s.argb, s.w, s.h))
        }
        if (got.isEmpty()) return null
        got.sort()
        return got[got.size / 2]
    }

    private fun showPcSettings() {
        val s = pcSettings
        val box = column()
        box.addView(label("These follow the PC; change them in IQScanner on the PC.", 13f, R.color.muted).also {
            it.setPadding(0, 0, 0, dp(10))
        })
        val rows = listOf(
            "Aim assist" to if (s.optBoolean("aim_assist", true)) "On" else "Off (free scanning)",
            "Grid" to if (s.optBoolean("grid", true)) "On" else "Off",
            "New segment at an overlap of" to "${(s.optDouble("overlap_trigger", 0.65) * 100).toInt()}%",
            "Scanner coverage angle" to "${s.optDouble("hfov", 64.0).toInt()}°",
            "Surface refinement" to if (s.optBoolean("clean_walls", true)) "On" else "Off",
            "Live stream to the PC" to if (link.isLinked) "${liveSize.ifEmpty { "–" }} · ${"%.0f".format(link.liveFps)} fps" else "–")
        for ((k, v) in rows) box.addView(settingRow(k, v))
        AlertDialog.Builder(this).setTitle("Scan settings").setView(box).setPositiveButton("OK", null).show()
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(6), dp(22), dp(4))
    }

    private fun label(t: String, size: Float, color: Int) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(getColor(color))
    }

    private fun settingRow(k: String, v: String) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(6), 0, dp(6))
        addView(label(k, 14f, R.color.muted).also {
            it.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(label(v, 14f, R.color.text).also { it.gravity = Gravity.END })
    }

    private fun button(text: String, style: Int, action: () -> Unit) = Button(this, null, 0, style).apply {
        this.text = text
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(8) }
    }

    // ================================================================ pairing
    /** The code reader, over the live area: the app never leaves (nothing stops). */
    private fun openPairing() {
        if (!hasPermission()) {
            pairAfterPermission = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_PERMISSION)
            return
        }
        lastBadCode = ""
        pairStatus.text = getString(R.string.link_looking)
        pairStatus.setTextColor(getColor(R.color.text))
        setVisible(pairView, true)
        hud.visibility = View.INVISIBLE
        val ps = pairScanner ?: PairScanner(this, pairPreview, { displayRotation() }, this).also { pairScanner = it }
        ps.start()
        getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, ui)
        refreshUi()
    }

    private fun closePairing() {
        pairScanner?.stop()
        getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        setVisible(pairView, false)
        hud.visibility = View.VISIBLE
        refreshUi()
    }

    override fun onPairCode(text: String) {
        if (pairView.visibility != View.VISIBLE) return
        val p = Pairing.parse(text)
        if (p == null) {
            if (text != lastBadCode) {
                lastBadCode = text
                pairStatus.text = "That is not an IQScanner code. Use the code in the Scanner tool on the PC."
                pairStatus.setTextColor(getColor(R.color.warning))
            }
            return
        }
        prefs.pairing = p
        link.reconnect()
        closePairing()
        toast("Linking to ${p.pcName}…")
    }

    override fun onPairProblem(text: String) {
        if (pairView.visibility != View.VISIBLE) return
        pairStatus.text = text
        pairStatus.setTextColor(getColor(R.color.danger))
    }

    /** A half turn of the phone (landscape to the other landscape) turns the reader's picture too. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            pairScanner?.updateTransform()
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        (if (Build.VERSION.SDK_INT >= 30) display?.rotation else windowManager.defaultDisplay.rotation)
            ?: Surface.ROTATION_90

    /** The cards fit the live area on any screen (at most their designed width). */
    private fun fitCards() {
        val w = overlay.width
        if (w <= 0) return
        for ((v, most) in listOf(card to 440, buildCard to 340)) {
            // (the folded build card is as wide as its one line)
            val want = if (v === buildCard && prefs.buildFolded) ViewGroup.LayoutParams.WRAP_CONTENT
            else minOf(dp(most), w - dp(32))
            val lp = v.layoutParams
            if ((want > 0 || want == ViewGroup.LayoutParams.WRAP_CONTENT) && lp.width != want) {
                lp.width = want
                v.layoutParams = lp
            }
        }
    }

    // ================================================================ developer menu
    private fun tapTitle() {
        val now = SystemClock.uptimeMillis()
        titleTaps.removeAll { now - it > 4000 }
        titleTaps.add(now)
        if (titleTaps.size >= 7) {
            titleTaps.clear()
            askDevPassword()
        }
    }

    private fun askDevPassword() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Password"
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.faint))
            setBackgroundResource(R.drawable.dialog_field_bg)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val box = column()
        box.addView(label("For your IQScanner supplier only.", 13f, R.color.muted).also {
            it.setPadding(0, 0, 0, dp(10))
        })
        box.addView(field)
        AlertDialog.Builder(this)
            .setTitle("Developer menu")
            .setView(box)
            .setPositiveButton("Open") { _, _ ->
                val pw = field.text.toString()
                Thread {
                    val ok = DevPassword.check(pw)
                    ui.post { if (ok) showDevMenu() else toast("Wrong password") }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDevMenu() {
        val box = column()
        val locked = prefs.lockedScanner
        val current = scanner.id
        box.addView(label(if (locked != null) "Scanner locked to this phone:\n${locked.describe()}"
        else "No scanner is locked to this phone." + (current?.let { "\nConnected: ${it.describe()}" } ?: ""),
            14f, R.color.text).also { it.setPadding(0, 0, 0, dp(6)) })
        val tr = tracker
        val diag = buildString {
            if (scanner.state == ScannerSource.State.LIVE) {
                append("Scanner mode: ").append(scanner.mode)
                if (scanner.fps > 0f) append(" · receiving ").append("%.0f".format(scanner.fps)).append(" fps")
                append(" · ").append(scanner.transfersText)
                append("\nLive view on this phone: ").append("%.0f".format(hud.shownFps)).append(" updates a second")
                scanner.health?.let { append("\n").append(it.text()) }
            }
            append("\nSettings: put back ").append(keeper.reapplied).append(" times")
            if (scanner.restarts > 0) append(" · stream restarted ").append(scanner.restarts).append(" times")
            val gap = synchronized(recentGaps) { recentGaps.maxOfOrNull { it.second } ?: 0L }
            if (gap > 0) append(" · longest wait between frames (10 s): ").append(gap).append(" ms")
            val busy = controlBusySeconds()
            if (busy > 0) append(" · a settings request has waited ").append(busy).append(" s")
            if (tr != null) {
                append("\nTracking: ").append(tr.state.name.lowercase()).append(" · ").append(tr.points)
                    .append(" corners · ").append("%.1f".format(tr.ms)).append(" ms a frame · ")
                    .append(tr.keyframeCount).append(" segments to re-find")
            }
            if (link.isLinked) {
                append("\nLive stream: ").append(liveSize.ifEmpty { "–" }).append(" · quality ").append(link.liveQuality)
                    .append(" · ").append("%.0f".format(link.liveFps)).append(" fps · ")
                    .append("%.1f".format(link.liveKbps / 1000f)).append(" Mbit/s")
            }
        }.trim()
        if (diag.isNotEmpty()) box.addView(label(diag, 12f, R.color.muted).also { it.setPadding(0, 0, 0, dp(6)) })
        var dlg: AlertDialog? = null
        if (locked == null && current != null) {
            box.addView(button("Lock this scanner to this phone", R.style.Btn_Primary) {
                confirm("Lock the scanner?", "${current.describe()} will be the only scanner this phone accepts.",
                    "Lock for good") {
                    prefs.lockedScanner = current
                    toast("Scanner locked to this phone")
                    dlg?.dismiss()
                }
            })
        }
        if (locked != null) {
            box.addView(button("Remove the scanner lock", R.style.Btn) {
                prefs.lockedScanner = null
                toast("Scanner lock removed")
                dlg?.dismiss()
            })
        }
        val refine = Switch(this).apply {
            text = "Surface refinement (on the PC)"
            textSize = 14f
            setTextColor(getColor(R.color.text))
            isChecked = pcSettings.optBoolean("clean_walls", true)
            isEnabled = link.isLinked
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(getColor(R.color.accent2), getColor(R.color.muted)))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(getColor(R.color.accent), getColor(R.color.border)))
            setPadding(0, dp(12), 0, dp(4))
            setOnCheckedChangeListener { _, on -> link.send(Proto.DEV, JSONObject().put("clean_walls", on)) }
        }
        box.addView(refine)
        box.addView(label("Merges doubled wall layers after each build.", 12f, R.color.faint))
        box.addView(button("Unpair from the PC", R.style.Btn_Danger) {
            prefs.pairing = null
            link.reconnect()
            dlg?.dismiss()
            refreshUi()
        })
        box.addView(label("IQScanner Link ${BuildConfig.VERSION_NAME} · ${prefs.phoneName}\nPhone id ${prefs.deviceId.take(8)}",
            11f, R.color.faint).also { it.setPadding(0, dp(12), 0, 0) })
        dlg = AlertDialog.Builder(this).setTitle("Developer menu").setView(box).setPositiveButton("Close", null).show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_PERMISSION = 7
        private const val REQ_EXPORT = 8
        private const val PC_BUILD_WAIT_MS = 45_000L
        private const val VIEW_QUALITY = 92
        private const val SHARP_OK = 0.55
        /** 1.1.9.4: a picture is followed when at least this share of its rows came with its frame. */
        private const val TRACK_FRESH = 0.85f
        private val BUILD_STEPS = listOf("send" to "Uploading scan data", "gpu" to "Preparing the 3D engine",
            "model" to "Reconstructing in 3D", "clean" to "Refining surfaces",
            "download" to "Receiving the 3D model", "load" to "Adding to the scene on the PC")
    }
}
