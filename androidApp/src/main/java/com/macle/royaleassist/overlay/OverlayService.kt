package com.macle.royaleassist.overlay

import androidx.compose.runtime.CompositionLocalProvider
import com.macle.royaleassist.overlay.LocalGlass
import android.view.animation.OvershootInterpolator
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.macle.royaleassist.L
import com.macle.royaleassist.MainActivity
import com.macle.royaleassist.R
import com.macle.royaleassist.RoyaleAssistApp
import com.macle.royaleassist.capture.ConsentActivity
import com.macle.royaleassist.capture.ScreenCapturer
import com.macle.royaleassist.lookup.VerifyActivity
import com.macle.royaleassist.lookup.RoyaleApiHealth
import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.lookup.ScreenHint
import com.macle.royaleassist.lookup.LookupOrigin
import com.macle.royaleassist.lookup.RoyaleApiWeb
import android.net.Uri
import com.macle.royaleassist.ocr.Box
import com.macle.royaleassist.ocr.NamePicker
import com.macle.royaleassist.ocr.NamePick
import com.macle.royaleassist.ocr.OcrLine
import com.macle.royaleassist.ocr.ScanRegion
import com.macle.royaleassist.image.toArgbImage
import com.macle.royaleassist.settings.OverlayPrefs
import com.macle.royaleassist.ui.OverlayStatus
import com.macle.royaleassist.ui.RoyalTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Foreground service that owns the floating bubble, the result panel, the scan-region editor and
 * the screen capture.
 *
 * Foreground type: `specialUse` while only the bubble is shown (Android 14+ forbids the
 * mediaProjection type before consent), upgraded to `mediaProjection|specialUse` once the user
 * grants capture consent.
 *
 * Panel lifecycle: results appear compact next to the bubble and hide after the auto-hide setting
 * ("not found" after [NOT_FOUND_HIDE_MS]; a deck card after at least [DECK_MIN_SHOW_MS]). Tapping
 * the panel pins it (timer cancelled, line list shown); the close button hides it; tapping the
 * bubble always starts a new scan. The deck arrows page through the recent decks ([deckPager]) and
 * restart the hide timer.
 *
 * RoyaleAPI's browser check ([RoyaleApiHealth]) is probed at start and every 5 minutes while the
 * service runs; when it needs doing again the bubble turns red with a "!" badge and the
 * notification says so.
 */
class OverlayService : Service() {


    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var wm: WindowManager
    private lateinit var capturer: ScreenCapturer
    private val app get() = application as RoyaleAssistApp

    private val owners = HashMap<View, OverlayViewOwner>()
    private var bubbleRoot: DragFrame? = null
    private var panelRoot: View? = null
    private var regionRoot: View? = null
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var panelParams: WindowManager.LayoutParams? = null
    /** -1 stashed at the left edge, 1 at the right edge, 0 fully visible. */
    private var tuckedSide = 0
    /** Window x of the fully visible panel. */
    private var homeX = 0
    private var homeY = 0
    /** Where the user left the panel; null fields mean "next to the bubble". */
    private val panelSpot by lazy { getSharedPreferences("overlay_panel", MODE_PRIVATE) }
    private var slide: ValueAnimator? = null

    private val panel = MutableStateFlow<PanelState>(PanelState.Hidden)
    private val pinned = MutableStateFlow(false)
    private val busy = MutableStateFlow(false)
    /** Which recent deck the card shows; back to the newest for every new result. */
    private val deckPager = DeckPager()
    /** Live overlay settings (opacity, size, auto-hide, deck view); DataStore changes apply at once. */
    private val prefs = MutableStateFlow(OverlayPrefs())
    private var job: Job? = null
    private var hideJob: Job? = null
    private var previewJob: Job? = null
    private var pendingCapture = false
    /** Fingerprints of the last scanned screen, so a manual correction can update its cache entry. */
    private var lastScreenKeys: com.macle.royaleassist.cache.ScreenCache.Keys? = null
    /** Last confirmed deck kept in memory so reopening the panel never captures or scans again. */
    private var lastSuccessfulPanel: PanelState.Result? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        capturer = ScreenCapturer(this)
        capturer.onStopped = {
            scope.launch {
                _status.update { it.copy(capturing = false) }
                goForeground(withProjection = false)
            }
        }
        createChannel()
        goForeground(withProjection = false)
        scope.launch {
            app.settings.overlayPrefs.collect { p ->
                val old = prefs.value
                prefs.value = p
                if (old.scale != p.scale) { clampBubble(); positionPanel() }
                if (p.alwaysPin && panelRoot != null) pinPanel()
            }
        }
        addBubble()
        _status.value = OverlayStatus(running = true, capturing = false)
        scope.launch(Dispatchers.IO) { RoyaleApiHealth.shared.watch(app.http) }
        scope.launch {
            RoyaleApiHealth.shared.state.map { it.needsVerification }.distinctUntilChanged().drop(1).collect {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
            }
        }
        scope.launch {
            // Re-run only a known selection after the user passed the RoyaleAPI check.
            VerifyActivity.verified.drop(1).collect {
                when (val current = panel.value) {
                    is PanelState.Result -> current.result?.hit?.let(::pickCandidate)
                        ?: current.pick.name?.let { pickLine(it, current.lines) }
                    is PanelState.NotFound -> {
                        val onlyChoice = current.candidates.singleOrNull()
                        if (onlyChoice != null) pickCandidate(onlyChoice)
                        else if (current.candidates.isEmpty()) {
                            current.pick?.name?.let { pickLine(it, current.lines) }
                        }
                    }
                    PanelState.Hidden -> Unit
                }
            }
        }
        L.i("service: created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_PROJECTION_GRANTED -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                if (data != null) onProjectionGranted(code, data)
            }
            ACTION_PROJECTION_DENIED -> {
                pendingCapture = false
                showPanel(PanelState.NotFound("Screen capture was not allowed. Tap the bubble to ask again."))
            }
            ACTION_CAPTURE -> onBubbleTap(forceScan = true)
            ACTION_EDIT_REGION -> scope.launch { showRegionEditor() }
            ACTION_SHOW_REGION -> scope.launch { flashRegion() }
            ACTION_DEBUG_SHOW -> if (com.macle.royaleassist.BuildConfig.DEBUG) debugPanel?.let { debugPanel = null; showPanel(it) }
        }
        return START_STICKY
    }

    private fun onProjectionGranted(code: Int, data: Intent) {
        goForeground(withProjection = true)
        val ok = capturer.start(code, data)
        _status.update { it.copy(capturing = ok) }
        if (!ok) {
            goForeground(withProjection = false)
            showPanel(PanelState.NotFound("Could not start screen capture."))
            return
        }
        if (pendingCapture) {
            pendingCapture = false
            // Let the consent dialog disappear before grabbing the screen.
            scope.launch { delay(600); onBubbleTap(forceScan = true) }
        }
    }

    // ---- foreground / notification ----

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Overlay", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentTitle("royaleAssist is running")
            .setContentText(
                when {
                    RoyaleApiHealth.shared.state.value.needsVerification -> "RoyaleAPI needs verification. Open royaleAssist."
                    else -> "Tap the crown bubble in a battle. Long-press it to set the scan region."
                },
            )
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
    }

    private fun goForeground(withProjection: Boolean) {
        val type = when {
            Build.VERSION.SDK_INT >= 34 ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    (if (withProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else -> 0
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification(), type)
        } catch (e: Exception) {
            L.e("service: startForeground(type=$type) failed", e)
        }
    }

    // ---- windows ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun overlayParams(width: Int, height: Int, extraFlags: Int = 0) = WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or extraFlags,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    /** Wraps Compose content in a view with lifecycle owners attached (see [OverlayViewOwner]). */
    private fun composeView(content: @Composable () -> Unit): ComposeView {
        val owner = OverlayViewOwner()
        return ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent { RoyalTheme(content) }
            owner.attach(this)
            owner.resume()
            owners[this] = owner
        }
    }

    private fun removeWindow(view: View?) {
        if (view == null) return
        runCatching { wm.removeView(view) }
        owners.remove(view)?.destroy()
    }

    private fun addBubble() {
        bubbleParams = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        ).apply {
            x = dp(8)
            y = resources.displayMetrics.heightPixels / 3
        }
        val root = DragFrame(
            this,
            onDrag = { dx, dy ->
                bubbleParams.x += dx
                bubbleParams.y += dy
                bubbleRoot?.let { wm.updateViewLayout(it, bubbleParams) }
            },
            onDragEnd = { clampBubble(); positionPanel() },
            onTap = { onBubbleTap() },
            onLongPress = { scope.launch { showRegionEditor() } },
        )
        val owner = OverlayViewOwner().also { owners[root] = it }
        root.addView(ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val isBusy by busy.collectAsState()
                val p by prefs.collectAsState()
                val health by RoyaleApiHealth.shared.state.collectAsState()
                RoyalTheme { Scaled(p.scale) { Bubble(isBusy, alpha = p.bubbleAlpha, warning = health.needsVerification) } }
            }
        })
        owner.attach(root)
        owner.resume()
        wm.addView(root, bubbleParams)
        bubbleRoot = root
    }

    private fun scaledDp(v: Int) = (v * resources.displayMetrics.density * prefs.value.scale).roundToInt()

    private fun clampBubble() {
        if (bubbleRoot == null) return
        val dm = resources.displayMetrics
        val size = scaledDp(56)
        bubbleParams.x = bubbleParams.x.coerceIn(0, dm.widthPixels - size)
        bubbleParams.y = bubbleParams.y.coerceIn(0, dm.heightPixels - size)
        bubbleRoot?.let { wm.updateViewLayout(it, bubbleParams) }
    }

    private fun showPanel(state: PanelState, pinRequested: Boolean = false) {
        if (state is PanelState.Result) {
            val result = state.result
            lastSuccessfulPanel = if (
                result?.stats != null && result.strongMatch &&
                decksFor(result, prefs.value.decksToShow).isNotEmpty()
            ) state else null
        } else if (state is PanelState.NotFound) {
            lastSuccessfulPanel = null
        }
        hideJob?.cancel()
        val pin = pinRequested || (prefs.value.alwaysPin && state !is PanelState.Hidden)
        // A new result always starts at the newest deck.
        deckPager.reset()
        panel.value = state
        if (state is PanelState.Hidden) { removePanel(); return }
        pinned.value = pin
        val wasTucked = tuckedSide != 0
        tuckedSide = 0
        if (panelRoot == null) {
            val params = overlayParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            )
            val view = composeView {
                val s by panel.collectAsState()
                val isPinned by pinned.collectAsState()
                val p by prefs.collectAsState()
                val deckIndex by deckPager.index.collectAsState()
                val glass = p.liquidGlass && p.deckOnly && Build.VERSION.SDK_INT >= 33 && capturer.isActive
                CompositionLocalProvider(LocalGlass provides glass) {
                Scaled(p.scale) {
                Panel(
                    state = s,
                    pinned = isPinned,
                    onPin = { pinPanel() },
                    onClose = { cancelJob(); showPanel(PanelState.Hidden) },
                    onRetry = { onBubbleTap(forceScan = true) },
                    onPickLine = { line -> pickLine(line, panel.value.linesOrEmpty) },
                    onVerify = { openVerifier() },
                    onPickCandidate = { candidate -> pickCandidate(candidate) },
                    alpha = p.panelAlpha,
                    deckOnly = p.deckOnly,
                    decksToShow = p.decksToShow,
                    scale = p.scale,
                    maxWidthDp = overlayMaxWidthDp(resources.displayMetrics.widthPixels / resources.displayMetrics.density, p.scale),
                    onRefresh = { tag -> refreshPlayer(tag) },
                    onOpenWeb = { tag -> openOnRoyaleApi(tag) },
                    deckIndex = deckIndex,
                    onDeckStep = { delta -> stepDeck(delta) },
                )
                }
                }
            }
            positionPanel(params)
            val root = SwipeFrame(this, { tuckedSide != 0 }, { isMiniDeck() }, ::dragPanel, ::releasePanel)
            // Compose looks for its lifecycle owner on the window's root view.
            owners.remove(view)?.let { owners[root] = it; it.attach(root) }
            root.addView(view)
            root.alpha = 0f
            root.scaleX = 0.8f
            root.scaleY = 0.8f
            wm.addView(root, params)
            panelRoot = root
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            positionPanel()
            if (wasTucked) slideTo(homeX)
        }
        panelRoot?.let { updateGlass(it) } // the deck may have just appeared or gone
        if (!pin) scheduleHide()
    }

    /** Moves the panel with the finger. */
    private fun dragPanel(totalDx: Int, totalDy: Int) {
        val p = panelParams ?: return
        slide?.cancel()
        hideJob?.cancel()
        p.x = (if (tuckedSide == 0) homeX else tuckedX(tuckedSide)) + totalDx
        p.y = (homeY + totalDy).coerceIn(0, maxPanelY())
        updatePanelWindow()
    }

    /** Finger lifted: leave it there, stash it if pushed past a side edge, or unstash it. */
    private fun releasePanel(totalDx: Int, totalDy: Int, vx: Float, vy: Float) {
        val p = panelParams ?: return
        val screen = resources.displayMetrics.widthPixels
        if (tuckedSide != 0) {
            if (totalDx == 0 && totalDy == 0 || totalDx * tuckedSide < 0) {
                tuckedSide = 0
                slideTo(homeX)
            } else {
                homeY = p.y
                slideTo(tuckedX(tuckedSide))
            }
            return
        }
        val throwX = p.x + (vx * THROW_SECONDS).toInt()
        homeY = (p.y + (vy * THROW_SECONDS).toInt()).coerceIn(0, maxPanelY())
        val past = p.width / 4
        val side = if (throwX < -past) -1 else if (throwX + p.width > screen + past) 1 else 0
        if (side != 0) {
            tuckedSide = side
            homeX = if (side < 0) 0 else (screen - p.width).coerceAtLeast(0)
            pinPanel() // a stashed panel must not time out
            slideTo(tuckedX(side))
        } else {
            homeX = throwX.coerceIn(0, (screen - p.width).coerceAtLeast(0))
            slideTo(homeX, homeY)
            scheduleHide()
        }
        if (totalDx != 0 || totalDy != 0) panelSpot.edit().putInt("x", homeX).putInt("y", homeY).apply()
    }

    private fun maxPanelY() = (resources.displayMetrics.heightPixels - (panelRoot?.height ?: 0)).coerceAtLeast(0)

    private fun tuckedX(side: Int): Int {
        val peek = dp(22)
        return if (side < 0) peek - (panelParams?.width ?: 0) else resources.displayMetrics.widthPixels - peek
    }

    private fun slideTo(x: Int, y: Int = homeY) {
        val p = panelParams ?: return
        slide?.cancel()
        val fromX = p.x
        val fromY = p.y
        slide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 340
            interpolator = OvershootInterpolator(0.9f)
            addUpdateListener {
                val t = it.animatedValue as Float
                p.x = fromX + ((x - fromX) * t).toInt()
                p.y = fromY + ((y - fromY) * t).toInt()
                updatePanelWindow()
            }
            start()
        }
    }

    /** Feeds the glass behind the deck card with the game pixels under it. */
    private fun updateGlass(root: View) {
        if (Build.VERSION.SDK_INT < 33) return
        if (!prefs.value.liquidGlass || !isMiniDeck() || !capturer.isActive) {
            capturer.stopLive()
            root.background = null
            return
        }
        if (root.background is GlassDrawable) return
        val glass = GlassDrawable(resources.displayMetrics.density)
        root.background = glass
        val at = IntArray(2)
        capturer.startLive(
            rect = {
                root.getLocationOnScreen(at)
                android.graphics.Rect(at[0], at[1], at[0] + root.width, at[1] + root.height)
            },
            onFrame = { frame -> root.post { glass.frame = frame } },
        )
    }

    private fun updatePanelWindow() {
        val p = panelParams ?: return
        panelRoot?.let { if (it.isAttachedToWindow) wm.updateViewLayout(it, p) }
    }

    /** (Re)starts the auto-hide timer for the shown, unpinned panel. */
    private fun scheduleHide() {
        hideJob?.cancel()
        val state = panel.value
        if (state is PanelState.Hidden || pinned.value) return
        val p = prefs.value
        val ms = panelHideDelayMs(state, p.autoHideSeconds, showsDeck(state, p.deckOnly, p.decksToShow))
        L.i("service: panel hides in $ms ms")
        hideJob = scope.launch {
            delay(ms)
            if (!pinned.value) {
                L.i("service: panel auto-hidden")
                showPanel(PanelState.Hidden)
            }
        }
    }

    /** Deck arrow: show an older (+1) or newer (-1) deck and give the user the full time again. */
    private fun stepDeck(delta: Int) {
        val count = decksFor((panel.value as? PanelState.Result)?.result, prefs.value.decksToShow).size
        val changed = deckPager.step(delta, count)
        L.i("service: deck ${deckPager.index.value + 1}/$count${if (changed) "" else " (end)"}")
        scheduleHide()
    }

    private fun pinPanel() {
        if (pinned.value) return
        hideJob?.cancel()
        pinned.value = true
        positionPanel()
        L.i("service: panel pinned")
    }

    private fun positionPanel(params: WindowManager.LayoutParams? = panelParams) {
        val p = params ?: return
        val dm = resources.displayMetrics
        val bubble = scaledDp(56)
        // One deck at a time; with several decks the card is wider by the two arrow columns.
        val paged = decksFor((panel.value as? PanelState.Result)?.result, prefs.value.decksToShow).size > 1
        val miniW = miniDeckWidthDp(miniDeckIconDp(maxPanelWidthDp(), paged), paged)
        val panelW = if (isMiniDeck()) scaledDp(miniW.roundToInt()) else scaledDp(264)
        // An explicit window width: WRAP_CONTENT windows are first measured at the platform's
        // preferred dialog width (~320 dp), which squeezes the content.
        p.width = panelW.coerceAtMost(dm.widthPixels)
        val gap = dp(6)
        val onLeft = bubbleParams.x + bubble / 2 < dm.widthPixels / 2
        val besideX = if (onLeft) bubbleParams.x + bubble + gap else bubbleParams.x - panelW - gap
        val fitsBeside = besideX >= 0 && besideX + panelW <= dm.widthPixels
        if (fitsBeside) {
            p.x = besideX
            p.y = bubbleParams.y.coerceIn(0, (dm.heightPixels - scaledDp(480)).coerceAtLeast(0))
        } else {
            // Large sizes: no room next to the bubble, so drop the panel below it (or above near the bottom).
            p.x = (bubbleParams.x + bubble / 2 - panelW / 2).coerceIn(0, (dm.widthPixels - panelW).coerceAtLeast(0))
            val below = bubbleParams.y + bubble + gap
            p.y = if (below + scaledDp(300) <= dm.heightPixels) below
            else (bubbleParams.y - scaledDp(300) - gap).coerceAtLeast(0)
        }
        if (panelSpot.contains("x")) {
            p.x = panelSpot.getInt("x", 0).coerceIn(0, (dm.widthPixels - p.width).coerceAtLeast(0))
            p.y = panelSpot.getInt("y", 0).coerceIn(0, (dm.heightPixels - scaledDp(150)).coerceAtLeast(0))
        }
        homeX = p.x
        homeY = p.y
        if (tuckedSide != 0) p.x = tuckedX(tuckedSide)
        panelRoot?.let { if (it.isAttachedToWindow) wm.updateViewLayout(it, p) }
    }

    /** Screen width in overlay dp (after the size setting), minus a small margin. */
    private fun maxPanelWidthDp(): Float {
        val dm = resources.displayMetrics
        return overlayMaxWidthDp(dm.widthPixels / dm.density, prefs.value.scale)
    }

    /** True while the panel shows only the 8 deck icons (narrower window). */
    private fun isMiniDeck() = prefs.value.deckOnly && panel.value is PanelState.Result

    private fun removePanel() {
        hideJob?.cancel()
        slide?.cancel()
        capturer.stopLive()
        val closing = panelRoot
        panelRoot = null
        panelParams = null
        tuckedSide = 0
        pinned.value = false
        closing?.animate()?.alpha(0f)?.scaleX(0.8f)?.scaleY(0.8f)?.setDuration(160)
            ?.withEndAction { removeWindow(closing) }?.start()
    }

    /** Full-display window: same pixel grid as the capture, including status bar and cutout. */
    private fun fullScreenParams(extraFlags: Int): WindowManager.LayoutParams {
        val b = if (Build.VERSION.SDK_INT >= 30) wm.maximumWindowMetrics.bounds else null
        val w = b?.width() ?: resources.displayMetrics.widthPixels
        val h = b?.height() ?: resources.displayMetrics.heightPixels
        return overlayParams(w, h, WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or extraFlags).apply {
            x = 0; y = 0
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun removeRegionWindow() {
        previewJob?.cancel()
        removeWindow(regionRoot)
        regionRoot = null
    }

    private suspend fun showRegionEditor() {
        removeRegionWindow()
        showPanel(PanelState.Hidden)
        val current = app.settings.currentScanRegion()
        val view = composeView {
            RegionEditor(
                initial = current,
                onSave = { r ->
                    scope.launch {
                        app.settings.setScanRegion(r)
                        L.i("service: scan region saved $r")
                        removeRegionWindow()
                        flashRegion()
                    }
                },
                onReset = {
                    scope.launch {
                        app.settings.setScanRegion(null)
                        L.i("service: scan region reset")
                        showRegionEditor()
                    }
                },
                onCancel = { removeRegionWindow() },
            )
        }
        wm.addView(view, fullScreenParams(0))
        regionRoot = view
        view.post {
            val loc = IntArray(2).also { view.getLocationOnScreen(it) }
            L.i("service: region editor at (${loc[0]},${loc[1]}) size ${view.width}x${view.height}")
        }
    }

    /** Flashes the saved scan region for a moment (touches pass through). */
    private suspend fun flashRegion() {
        removeRegionWindow()
        val region = app.settings.currentScanRegion()
        val view = composeView { RegionPreview(region) }
        wm.addView(view, fullScreenParams(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE))
        regionRoot = view
        L.i("service: showing scan region $region")
        previewJob = scope.launch {
            delay(REGION_FLASH_MS)
            if (regionRoot === view) removeRegionWindow()
        }
    }

    private fun setOverlaysVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.INVISIBLE
        bubbleRoot?.visibility = v
        panelRoot?.visibility = v
        regionRoot?.visibility = v
    }

    private suspend fun awaitFrame() = suspendCancellableCoroutine { cont ->
        Choreographer.getInstance().postFrameCallback { cont.resume(Unit) }
    }

    private fun bubbleBox(): Box {
        val s = scaledDp(56)
        return Box(bubbleParams.x, bubbleParams.y, bubbleParams.x + s, bubbleParams.y + s)
    }

    // ---- actions ----

    private fun cancelJob() {
        job?.cancel()
        busy.value = false
    }

    private fun openVerifier() {
        val q = when (val current = panel.value) {
            is PanelState.Result -> current.result?.hit?.tag?.let { "#$it" } ?: current.pick.name?.text
            is PanelState.NotFound -> current.candidates.singleOrNull()?.tag?.let { "#$it" } ?: current.pick?.name?.text
            PanelState.Hidden -> null
        }
        startActivity(VerifyActivity.intent(this, q))
    }

    private fun onBubbleTap(forceScan: Boolean = false): Boolean {
        if (job?.isActive == true) return false
        if (app.ownScreensResumed > 0) {
            // Our own setup/history screen is in front: reading it would "find" players named
            // "Overlay" or "Permissions".
            L.i("service: own screen in front, not scanning")
            showPanel(PanelState.NotFound("Open the game first: royaleAssist is on screen."))
            return false
        }
        // A confirmed deck is already in memory. A normal bubble tap simply keeps/reopens it;
        // the compact card's refresh control is the explicit request for a new screen scan.
        if (!forceScan) {
            val current = panel.value as? PanelState.Result
            val currentResult = current?.result
            val hasCurrentDeck = currentResult?.stats != null && currentResult.strongMatch &&
                decksFor(currentResult, prefs.value.decksToShow).isNotEmpty()
            if (hasCurrentDeck) {
                L.i("service: confirmed deck already visible; no capture or lookup needed")
                return true
            }
            if (panel.value is PanelState.Hidden) {
                lastSuccessfulPanel?.let { remembered ->
                    L.i("service: reopening confirmed deck #${remembered.result?.stats?.tag} from memory; no capture, OCR or network")
                    showPanel(remembered, pinRequested = true)
                    return true
                }
            }
        }
        if (regionRoot != null) removeRegionWindow()
        if (!capturer.isActive) {
            L.i("service: no projection, asking for consent")
            pendingCapture = true
            startActivity(ConsentActivity.intent(this))
            return false
        }
        lastSuccessfulPanel = null
        job = scope.launch { runScan() }
        return true
    }

    private suspend fun runScan() {
        busy.value = true
        val keepPinned = pinned.value
        // Every ImageReader frame is a full-resolution bitmap. Keep one clear owner and recycle it
        // after OCR and any optional debug export have finished.
        var capturedBitmap: Bitmap? = null
        try {
            val exclude = bubbleBox()
            val t0 = System.currentTimeMillis()
            val bmp = capturer.capture {
                setOverlaysVisible(false)
                awaitFrame(); awaitFrame()
                delay(40)
            }
            capturedBitmap = bmp
            setOverlaysVisible(true)
            if (bmp == null) {
                showPanel(PanelState.NotFound("Could not grab the screen. Tap the bubble to try again."))
                return
            }
            val tCapture = System.currentTimeMillis() - t0
            val region = app.settings.currentScanRegion()
            val save = app.settings.saveScans.first()
            lastScreenKeys = null
            // Same screen as an earlier tap (same name/clan pixels)? Show that result at once.
            val tHash0 = System.currentTimeMillis()
            // The shared code works on plain ARGB pixels; one copy of the frame serves the hash, OCR and keys.
            val frame = withContext(Dispatchers.Default) { bmp.toArgbImage() }
            val hit = try {
                withContext(Dispatchers.Default) { app.screenCache.find(frame) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.w("service: screen cache lookup failed: ${e.message}")
                null
            }
            val tHash = System.currentTimeMillis() - tHash0
            if (hit != null && hit.result.strongMatch && hit.result.stats != null) {
                showScreenHit(bmp, region, hit, tCapture, tHash, System.currentTimeMillis() - t0, save, keepPinned)
                return
            } else if (hit != null) {
                L.w("service: ignored unverified screenshot-cache entry for #${hit.entity.tag}; running OCR again")
            }
            val fallback = app.settings.fullScreenFallback.first()
            val ocr = withContext(Dispatchers.Default) { app.analyzer.scan(frame, region, exclude, fallback) }
            val name = ocr.pick.name
            if (name == null) {
                val diagnosticNote = "manual scan: no name found"
                L.w("service: $diagnosticNote; picker=${ocr.pick.reason}")
                if (save) app.recorder.record(
                    bmp, region, ocr, null,
                    mapOf("capture" to tCapture, "ocr" to ocr.millis),
                    diagnosticNote,
                )
                val message = "No name in the scan region. Long-press the bubble to adjust it."
                showPanel(PanelState.NotFound(message, ocr.lines, ocr.pick), pinRequested = keepPinned)
                return
            }
            val tLookup0 = System.currentTimeMillis()
            val result = app.analyzer.lookupPick(ocr.pick)
            val lookupMillis = System.currentTimeMillis() - tLookup0
            val total = System.currentTimeMillis() - t0
            L.i(
                "service: scan done in $total ms " +
                    "(capture $tCapture, screen cache $tHash, OCR ${ocr.millis}, lookup $lookupMillis; " +
                    "${ocr.mode}${if (ocr.expanded) ", region grown" else ""})"
            )
            // Remember this screen for an instant answer on the next tap.
            // Keep the current screenshot key in memory even when identity is ambiguous.
            // It is written to the persistent cache only after a strong match or user selection.
            val keys = withContext(Dispatchers.Default) { app.screenCache.keysFor(frame, ocr.pick) }
            lastScreenKeys = keys
            if (keys != null && result?.stats != null && result.strongMatch) {
                app.appScope.launch {
                    runCatching { app.screenCache.put(keys, result) }
                        .onFailure { L.w("service: screen cache put failed: ${it.message}") }
                }
            }
            if (save) {
                val timings = mapOf("capture" to tCapture, "screenHash" to tHash, "ocr" to ocr.millis, "lookup" to System.currentTimeMillis() - tLookup0, "total" to total)
                val screen = mapOf(
                    "hit" to "false",
                    "stored" to (keys != null && result?.stats != null && result.strongMatch).toString(),
                )
                app.recorder.record(
                    bmp, region, ocr, result, timings,
                    screenCache = screen,
                )
            }
            val found = result?.stats != null && result.strongMatch
            val possible = result
                ?.takeIf { !it.strongMatch && it.stats == null }
                ?.let { (listOfNotNull(it.hit) + it.alternatives).distinctBy { hit -> hit.tag }.take(4) }
                .orEmpty()
            val failureMessage = result?.let { r ->
                if (possible.isNotEmpty()) "Player identity is not confirmed. Select the opponent from the possible matches, or correct the detected name below."
                else r.error
            } ?: "Player not found"
            showPanel(
                if (found) PanelState.Result(ocr.lines, ocr.pick, result)
                else PanelState.NotFound(
                    failureMessage,
                    ocr.lines,
                    ocr.pick,
                    possible,
                    needsVerification = result?.needsVerification == true,
                ),
                // Keep a confirmed opponent deck visible over the game. A result that did
                // not pass the strong identity check remains transient so an uncertain match
                // cannot become a persistent overlay.
                pinRequested = keepPinned || found,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            L.e("service: scan failed", e)
            showPanel(PanelState.NotFound("Scan failed: ${e.message}"))
        } finally {
            setOverlaysVisible(true)
            busy.value = false
            capturedBitmap?.let { bitmap ->
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    /** Shows the result stored for this screen: no OCR, no network. */
    private suspend fun showScreenHit(
        bmp: android.graphics.Bitmap, region: com.macle.royaleassist.ocr.ScanRegion, hit: com.macle.royaleassist.cache.ScreenCache.Hit,
        tCapture: Long, tHash: Long, total: Long, save: Boolean, keepPinned: Boolean,
    ) {
        val e = hit.entity
        val nameLine = OcrLine(e.nameText, Box(e.nameLeft, e.nameTop, e.nameRight, e.nameBottom), 1f, "screenshot cache")
        // Locals: the entity lives in :shared, so its properties cannot be smart-cast here.
        val clanText = e.clanText; val cl = e.clanLeft; val ct = e.clanTop; val cr = e.clanRight; val cb = e.clanBottom
        val clanLine = if (clanText != null && cl != null && ct != null && cr != null && cb != null) {
            OcrLine(clanText, Box(cl, ct, cr, cb), 1f, "screenshot cache")
        } else null
        val pick = com.macle.royaleassist.ocr.NamePick(nameLine, clanLine, reason = "cache hit by screenshot")
        val why = "cache hit by screenshot: ${hit.describe()}; no OCR, no network"
        L.i("service: $why, shown in $total ms")
        val result = hit.result.copy(
            cached = true, screenHit = true,
            log = listOf(why) + hit.result.log,
        )
        lastScreenKeys = com.macle.royaleassist.cache.ScreenCache.keyOf(e)?.let { com.macle.royaleassist.cache.ScreenCache.Keys(it, e.nameText, e.clanText) }
        showPanel(PanelState.Result(listOfNotNull(nameLine, clanLine), pick, result), pinRequested = keepPinned || result.strongMatch)
        app.appScope.launch { runCatching { app.cache.touch(e.tag, System.currentTimeMillis(), com.macle.royaleassist.cache.PlayerEntity.VIA_SCREENSHOT) } }
        if (save) {
            val timings = mapOf("capture" to tCapture, "screenHash" to tHash, "total" to total)
            val screen = mapOf(
                "hit" to "true",
                "entryId" to e.id.toString(),
                "tag" to e.tag,
                "nameText" to e.nameText,
                "nameDistance" to hit.nameDistance.toString(),
                "clanDistance" to (hit.clanDistance?.toString() ?: "-"),
                "maxDistance" to com.macle.royaleassist.cache.ScreenHash.MAX_DISTANCE.toString(),
                "ageSeconds" to (hit.ageMs / 1000).toString(),
                "storedScreens" to hit.checked.toString(),
            )
            app.recorder.record(bmp, region, null, result, timings, "cache hit by screenshot", screenCache = screen)
        }
    }

    /** A manual correction (picked line, refresh) becomes the answer for the last scanned screen. */
    private fun rememberForLastScreen(r: com.macle.royaleassist.lookup.LookupResult) {
        val keys = lastScreenKeys ?: return
        if (r.stats == null || !r.strongMatch) return
        app.appScope.launch { runCatching { app.screenCache.put(keys, r) } }
    }

    /** Opens the player page in the browser; works from the service because we hold the overlay permission. */
    private fun openOnRoyaleApi(tag: String) {
        val url = RoyaleApiWeb.playerUrl(tag)
        L.i("service: opening $url")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            showPanel(PanelState.Hidden)
        } catch (e: Exception) {
            L.e("service: cannot open browser", e)
        }
    }

    /** Re-fetches the pinned player, bypassing the cache. */
    private fun refreshPlayer(tag: String) {
        val cur = panel.value as? PanelState.Result ?: return
        cancelJob()
        job = scope.launch {
            busy.value = true
            try {
                val r = cur.result?.let { app.lookup.refresh(it) } ?: app.lookup.refresh(tag)
                rememberForLastScreen(r)
                showPanel(
                    if (r.stats != null && r.strongMatch) PanelState.Result(cur.lines, cur.pick, r)
                    else PanelState.NotFound(
                        r.error ?: "Refresh failed",
                        cur.lines,
                        cur.pick,
                        needsVerification = r.needsVerification,
                    ),
                    pinRequested = true,
                )
            } finally {
                busy.value = false
            }
        }
    }

    private fun pickCandidate(candidate: PlayerHit) {
        cancelJob()
        val previous = panel.value
        val lines = previous.linesOrEmpty
        val pick = when (previous) {
            is PanelState.NotFound -> previous.pick
            is PanelState.Result -> previous.pick
            PanelState.Hidden -> null
        } ?: NamePick(null, null)
        L.i("service: user selected candidate #${candidate.tag} (${candidate.name})")
        job = scope.launch {
            busy.value = true
            try {
                val result = app.lookup.lookup("#${candidate.tag}", ScreenHint(), origin = LookupOrigin.Overlay)
                result.takeIf { it.stats != null && it.strongMatch }?.let(::rememberForLastScreen)
                showPanel(
                    if (result.stats != null && result.strongMatch) PanelState.Result(lines, pick, result)
                    else PanelState.NotFound(
                        result.error ?: "Could not load this player's profile. Try again or verify RoyaleAPI.",
                        lines,
                        pick,
                        candidates = listOf(candidate),
                        needsVerification = result.needsVerification,
                    ),
                    pinRequested = true,
                )
            } finally {
                busy.value = false
            }
        }
    }

    private fun pickLine(line: OcrLine, lines: List<OcrLine>) {
        cancelJob()
        val pick = NamePicker.pickWithName(line, lines)
        L.i("service: user picked '${line.text}' (clan '${pick.clan?.text}')")
        job = scope.launch {
            busy.value = true
            try {
                val result = app.analyzer.lookupPick(pick)
                // A manual OCR correction is not player verification; cache only a strong identity.
                result?.let(::rememberForLastScreen)
                val found = result?.stats != null && result.strongMatch
                val possible = result
                    ?.takeIf { it.stats == null && !it.strongMatch }
                    ?.let { (listOfNotNull(it.hit) + it.alternatives).distinctBy { hit -> hit.tag }.take(4) }
                    .orEmpty()
                showPanel(
                    if (found) PanelState.Result(lines, pick, result)
                    else PanelState.NotFound(
                        result?.error ?: "Could not confidently identify this player. Check the clan and scan again.",
                        lines,
                        pick,
                        possible,
                        result?.needsVerification == true,
                    ),
                    pinRequested = true,
                )
            } finally {
                busy.value = false
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        capturer.shutdown()
        removeWindow(panelRoot) // no close animation while the service dies
        panelRoot = null
        removePanel()
        removeRegionWindow()
        removeWindow(bubbleRoot)
        bubbleRoot = null
        owners.values.forEach { it.destroy() }
        _status.value = OverlayStatus(running = false, capturing = false)
        L.i("service: destroyed")
        super.onDestroy()
    }

    companion object {
        /** How far a thrown card travels, in seconds of its release speed. */
        private const val THROW_SECONDS = 0.14f
        const val ACTION_START = "com.macle.royaleassist.START"
        const val ACTION_STOP = "com.macle.royaleassist.STOP"
        const val ACTION_CAPTURE = "com.macle.royaleassist.CAPTURE"
        const val ACTION_EDIT_REGION = "com.macle.royaleassist.EDIT_REGION"
        const val ACTION_SHOW_REGION = "com.macle.royaleassist.SHOW_REGION"
        const val ACTION_PROJECTION_GRANTED = "com.macle.royaleassist.PROJECTION_GRANTED"
        const val ACTION_PROJECTION_DENIED = "com.macle.royaleassist.PROJECTION_DENIED"
        /** Debug builds only: shows [debugPanel] as if a scan had produced it (overlay UI tests). */
        const val ACTION_DEBUG_SHOW = "com.macle.royaleassist.DEBUG_SHOW"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val AUTO_HIDE_MS = 10_000L
        const val REGION_FLASH_MS = 2_500L
        private const val CHANNEL = "overlay"
        private const val NOTIF_ID = 7

        /** Panel state for [ACTION_DEBUG_SHOW]; set by the debug harness. */
        @Volatile
        var debugPanel: PanelState? = null

        private val _status = MutableStateFlow(OverlayStatus())
        val status: StateFlow<OverlayStatus> = _status.asStateFlow()

        fun start(context: Context) {
            context.startForegroundService(Intent(context, OverlayService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }

        /** Starts the service if needed and sends it [action]. */
        fun send(context: Context, action: String) {
            context.startForegroundService(Intent(context, OverlayService::class.java).setAction(action))
        }
    }
}
