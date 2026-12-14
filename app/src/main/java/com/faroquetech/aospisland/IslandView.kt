package com.faroquetech.aospisland

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Most extra activity bubbles that can sit to the left of the pill. */
private const val MAX_BUBBLES = 4
/** Bubbles never extend further left than this from the screen edge (the clock lives there). */
private const val BUBBLE_CLOCK_SAFE_DP = 84f
/** Up to this many bubbles sit side by side; beyond it they slide together into a stack. */
private const val BUBBLES_BEFORE_STACK = 3
private const val STYLE_MONET = 3
private const val STYLE_ADAPTIVE = 4

/**
 * The island itself. A black shape (width / height / corner radius driven by springs) that is always horizontally
 * centred in this view and anchored at y = 0. The host window is positioned so that the shape wraps the camera cutout.
 *
 * States: hidden (collapsed into the cutout), compact (content on both sides of the cutout), expanded (card),
 * plus a detached "bubble" for a second simultaneous activity.
 */
class IslandView(context: Context) : ViewGroup(context) {
    private enum class Mode { COMPACT, EXPANDED }

    // ---- host callbacks ----
    var onSizeNeeded: ((Int, Int) -> Unit)? = null
    var onAction: ((ActivityAction) -> Unit)? = null
    var onOpen: ((IslandActivity) -> Unit)? = null
    var onCycle: ((Int) -> Unit)? = null
    var onSwap: ((IslandActivity) -> Unit)? = null
    var onClear: ((IslandActivity) -> Unit)? = null
    var onExpandedChanged: ((Boolean) -> Unit)? = null
    /** Diagnostics: one line per brand-new activity while "Auto-expand for apps" has entries (host reports it to the app). */
    var onAutoExpandDebug: ((String) -> Unit)? = null
    /** The host makes the island window focusable while a card text field is being typed in (keyboard), and not focusable again after. */
    var onInputMode: ((Boolean) -> Unit)? = null
    /** Real status-bar clock right edge in screen x, measured by the SystemUI host; -1 = unknown (use the estimate). */
    var realClockRight: Int = -1
    private var inputMode = false
    private fun endInput() { if (inputMode) (card as? LiveCard)?.endTyping() }

    var config = IslandConfig()
        set(v) {
            val old = field
            field = v; configureSprings()
            refreshMonet()
            val rp = rawPrimary
            // style / visualizer changes re-skin the surface and accents; rebind from the raw activities or rebuild cards
            val vizChanged = old.showVisualizer != v.showVisualizer || old.realtimeVisualizer != v.realtimeVisualizer || old.visualizerDp != v.visualizerDp || old.visualizerTopPadDp != v.visualizerTopPadDp
            if ((old.islandStyle != v.islandStyle || vizChanged)) {
                if (vizChanged) { card?.let { endInput(); removeView(it) }; card = null; cardFamily = -2 }
                if (rp != null) bind(rp, rawExtras) else applyTargets()
            } else applyTargets()
            if (old.bubbleSizeDp != v.bubbleSizeDp || old.bubbleExtraWDp != v.bubbleExtraWDp || old.bubbleExtraHDp != v.bubbleExtraHDp) requestLayout()   // the bubbles' measured glyph size follows the geometry
            // glass material sliders (and style switches): drop the card's cached refraction effect and re-apply
            if (old.islandStyle != v.islandStyle || old.glassBlurDp != v.glassBlurDp || old.glassRefrHeightPct != v.glassRefrHeightPct || old.glassRefrAmountPct != v.glassRefrAmountPct || old.glassAberrationPct != v.glassAberrationPct) {
                card?.let { it.tag = null; it.setRenderEffect(null) }
                applyVisuals()
            }
            if (old.topClearanceDp != v.topClearanceDp) { requestLayout(); sTop.snap(sTop.target) }   // the window moves instantly; the pill must not lag behind or it shows cut
            // feature switched off: never stay hidden (runs after the applyTargets above, so re-apply explicitly)
            if (fullscreenHidden && !v.hideInFullscreen) { fullscreenHidden = false; applyTargets() }
            // feature just switched on: refresh the recorded verdict with a fresh dispatch so a stale one
            // (e.g. an old post-resize lie) cannot hide the island the moment the toggle goes on
            if (!old.hideInFullscreen && v.hideInFullscreen) try { requestApplyInsets() } catch (_: Throwable) { }
            retintSurface(false)
            invalidate()
        }
    var suppressed = false
        set(v) { if (field != v) { field = v; applyTargets() } }
    /** True while the keyguard is showing: the island is completely hidden on the lock screen (the Now Bar takes over). */
    var lockHidden = false
        set(v) { if (field == v) return; field = v; if (v) { sA.snap(0f); sBs.forEach { it.snap(0f); it.target = 0f }; visibility = INVISIBLE }; applyTargets() }

    /** Swipe right on the compact pill hides it into the cutout; swipe left (or tap) on the cutout shows it again. */
    private var userHidden = false

    /** Deck mode: swipe down on a bubble piles every activity on top of one another, ColorOS style. */
    private var deck = false

    val isExpanded: Boolean get() = mode == Mode.EXPANDED && primary != null

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private fun dpf(v: Float) = v * d

    // ---- geometry (px) ----
    private var holeW = dp(30)
    private var pillH = dp(36)
    private var screenW = resources.displayMetrics.widthPixels

    // ---- state ----
    private var primary: IslandActivity? = null
    private var extras: List<IslandActivity> = emptyList()
    private var mode = Mode.COMPACT
    private var initialized = false
    private var fullscreenHidden = false
    /** Uptime of the last window resize we asked for ourselves; insets arriving just after are suspect. */
    private var lastSelfResizeAt = 0L
    /** Fullscreen-hide bookkeeping: the latest DISPATCHED status-bar verdict and when it arrived. */
    private var fsVerdictHidden = false
    private var fsVerdictAt = 0L
    private var fsHiddenAt = 0L

    /**
     * Fullscreen hide v3. The island's own window resizes trigger an extra insets dispatch that some ROMs use
     * to lie ("status bar hidden" right after a tap-to-expand), and on this ROM the cached rootWindowInsets
     * is ALWAYS wrong (claims hidden even on the home screen). So: the listener only RECORDS verdicts; this
     * poller acts on them with time confirmation and never trusts a verdict that is younger than ~600 ms or
     * arrived within ~900 ms of one of our own resizes — instead it forces a fresh dispatch (requestApplyInsets)
     * so the next poll judges a re-l dispatched truth. A verdict is never lost: a real fullscreen hide that
     * races a resize still hides as soon as the suspect window passes. A "visible" verdict unhides at once
     * (they have always been truthful).
     */
    private val fsPoller = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            if (Build.VERSION.SDK_INT >= 30 && config.hideInFullscreen && fsVerdictAt > 0L) {
                val now = SystemClock.uptimeMillis()
                val sinceVerdict = now - fsVerdictAt
                val sinceResize = now - lastSelfResizeAt
                if (!fullscreenHidden && fsVerdictHidden) {
                    if (sinceVerdict > 3000 || sinceResize < 900) {
                        // stale or possibly post-resize lie: force a re-dispatch so the verdict gets refreshed;
                        // never hide on a verdict we could not re-confirm
                        if (sinceVerdict > 400) try { requestApplyInsets() } catch (_: Throwable) { }
                    } else if (sinceVerdict > 500) {
                        fsHiddenAt = now; fullscreenHidden = true; applyTargets()
                    }
                } else if (fullscreenHidden && !fsVerdictHidden) {
                    fullscreenHidden = false; applyTargets()
                }
            }
            postDelayed(this, 250)
        }
    }

    // ---- children ----
    private val lead = LeadView(context)
    private val trail = TrailView(context)
    private val bubbles = List(MAX_BUBBLES) { LeadView(context) }
    private var card: Card? = null
    private var cardFamily = -1
    private var cardH = 0
    private var compactW = 0
    private var leadSize = 0
    private var trailW = 0

    // ---- springs ----
    private val sW = Spring(0f)
    private val sH = Spring(0f)
    private val sR = Spring(0f)
    private val sP = Spring(0f, restDelta = 0.002f)   // 0 compact .. 1 expanded (content cross-fade)
    private val sA = Spring(0f, restDelta = 0.004f)   // island visibility
    private val sBs = List(MAX_BUBBLES) { Spring(0f, restDelta = 0.004f) }   // bubble visibility
    private val sOv = Spring(0f, restDelta = 0.004f)   // 0 = bubbles spaced normally, 1 = tucked behind one another (more than 3)
    private val sDk = Spring(0f, restDelta = 0.004f)   // 0 = normal, 1 = deck: all bubbles piled on top of one another (swipe down on a bubble)
    private val sTop = Spring(0f)                      // vertical offset: the expanded card sits below the status bar
    private val sDg = Spring(0f, restDelta = 0.2f)     // horizontal clock-dodge offset in px (0 = normal position)
    private val sSt = Spring(0f, restDelta = 0.004f)   // 0 = hidden, 1 = full-size island stacked behind the pill
    private var winTopPx = 0
    private fun statusBarPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(26)
    }
    /** Top of the expanded card inside the window: just under the status bar. */
    private fun expTop(): Float = max(0f, (statusBarPx() + dp(6) - winTopPx).toFloat())

    private val shapePath = Path()
    private val shapeRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    // ---- Island / pill / bubble surface ----
    // style 0 = solid black, 1 = liquid glass (clear, specular highlight, bright rim), 2 = frost glass (milky, grainy, diffuse).
    // Both glass styles are translucent tints; Android has no per-shape backdrop blur for overlay windows, so frost is simulated.
    private val gBase = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gMilk = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gSheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0f, 1f, 1f, intArrayOf(0x59FFFFFF, 0x00FFFFFF, 0x26FFFFFF), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
    }
    private val gSpec = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0.06f, 0f, 0.5f, 0xA6FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
    }
    private val gDiffuse = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0f, 0f, 1f, intArrayOf(0x4DFFFFFF, 0x00FFFFFF, 0x12FFFFFF), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
    }
    private val gRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        shader = LinearGradient(0f, 0f, 1f, 1f, intArrayOf(0xE6FFFFFF.toInt(), 0x26FFFFFF, 0x80FFFFFF.toInt()), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
    }
    private val gEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val gGrain = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val n = 96; val px = IntArray(n * n); val rnd = java.util.Random(7)
        for (i in px.indices) { val v = if (rnd.nextBoolean()) 255 else 0; px[i] = Color.argb(rnd.nextInt(256), v, v, v) }
        shader = BitmapShader(Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }
    private val gM = Matrix()

    // ---- Material You (style 3) + Adaptive (style 4) ----
    private var rawPrimary: IslandActivity? = null
    private var rawExtras: List<IslandActivity> = emptyList()
    /** Material You palette, read from the system dynamic colors (Android 12+); mint fallback on older versions. */
    private var moBase = 0xFF16403B.toInt()
    private var moPrimary = 0xFF72E5D5.toInt()
    private var moRim = 0xFF72E5D5.toInt()
    /** Adaptive surface: the color currently drawn (animated) and the one it is heading to. */
    private var surfaceCur = Color.BLACK
    private var surfaceTarget = Color.BLACK
    private var surfaceAnim: ValueAnimator? = null
    private val gTone = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gFx = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun sysColor(id: Int, fallback: Int): Int =
        if (Build.VERSION.SDK_INT >= 31) try { context.getColor(id) } catch (ignored: Throwable) { fallback } else fallback

    private fun refreshMonet() {
        moBase = sysColor(android.R.color.system_accent1_800, 0xFF16403B.toInt())
        moPrimary = sysColor(android.R.color.system_accent1_200, 0xFF72E5D5.toInt())
        moRim = sysColor(android.R.color.system_accent1_300, 0xFF72E5D5.toInt())
    }

    /** Material You re-colors the accent of non-semantic activities with the system primary; calls, recording and charging keep theirs. */
    private fun styled(a: IslandActivity): IslandActivity {
        if (config.islandStyle != STYLE_MONET) return a
        return when (a.kind) {
            Kind.MEDIA, Kind.LIVE, Kind.BLUETOOTH, Kind.HOTSPOT -> a.copy(accent = moPrimary)
            else -> a
        }
    }

    /** Deep tonal surface derived from an app / album-art / notification color. Neutral sources give a neutral near-black. */
    private fun adaptiveSurface(src: Int): Int {
        val hsv = FloatArray(3); Color.colorToHSV(src, hsv)
        hsv[1] = if (hsv[1] < 0.12f) 0f else (hsv[1] * 0.85f).coerceIn(0.3f, 0.8f)
        hsv[2] = 0.30f
        return Color.HSVToColor(hsv)
    }

    private fun tintFor(a: IslandActivity?): Int {
        if (a == null) return Color.BLACK
        return adaptiveSurface(if (a.surfaceColor != 0) a.surfaceColor else a.accent)
    }

    private fun retintSurface(animate: Boolean) {
        val tgt = tintFor(primary)
        if (tgt == surfaceTarget && surfaceAnim != null) return
        if (tgt == surfaceTarget && surfaceCur == tgt) return
        surfaceTarget = tgt
        surfaceAnim?.cancel(); surfaceAnim = null
        if (!animate || config.islandStyle != STYLE_ADAPTIVE || surfaceCur == tgt) { surfaceCur = tgt; invalidate(); return }
        surfaceAnim = ValueAnimator.ofObject(ArgbEvaluator(), surfaceCur, tgt).apply {
            duration = 380L
            addUpdateListener { surfaceCur = it.animatedValue as Int; invalidate() }
            start()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) { super.onConfigurationChanged(newConfig); refreshMonet(); invalidate() }

    private fun withAlpha(c: Int, al: Float) = Color.argb((Color.alpha(c) * al).toInt().coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))

    /** Flat tonal fill + soft rim, shared by Material You and Adaptive. */
    private fun drawTonal(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float, al: Float, base: Int, rimColor: Int, lit: Boolean) {
        gTone.style = Paint.Style.FILL; gTone.color = withAlpha(base, al)
        c.drawRoundRect(l, t, r, b, rad, rad, gTone)
        if (lit) {
            gM.setScale(r - l, b - t); gM.postTranslate(l, t)
            gDiffuse.shader.setLocalMatrix(gM); gDiffuse.alpha = (255 * 0.5f * al).toInt()
            c.drawRoundRect(l, t, r, b, rad, rad, gDiffuse)
        }
        val sw = dpf(1f)
        gTone.style = Paint.Style.STROKE; gTone.strokeWidth = sw; gTone.color = withAlpha(rimColor, al)
        c.drawRoundRect(l + sw / 2f, t + sw / 2f, r - sw / 2f, b - sw / 2f, max(0f, rad - sw / 2f), max(0f, rad - sw / 2f), gTone)
        gTone.style = Paint.Style.FILL
    }

    private fun drawSurface(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float, a: Float, tint: Int = Color.BLACK) {
        val w = r - l; val h = b - t
        val al = a.coerceIn(0f, 1f)
        if (w <= 0f || h <= 0f || al <= 0f) return
        val style = config.islandStyle
        if (style == STYLE_MONET) { drawTonal(c, l, t, r, b, rad, al, moBase, withAlpha(moRim, 0.35f), false); return }
        if (style == STYLE_ADAPTIVE) {
            val hsv = FloatArray(3); Color.colorToHSV(tint, hsv); hsv[2] = 0.8f
            drawTonal(c, l, t, r, b, rad, al, tint, withAlpha(Color.HSVToColor(hsv), 0.3f), true); return
        }
        if (style != 1 && style != 2) {
            paint.alpha = (255 * al).toInt(); c.drawRoundRect(l, t, r, b, rad, rad, paint); paint.alpha = 255
            if (config.amoledBorder && min(w, h) >= dp(12)) {
                val sw = dpf(1.2f)
                gEdge.strokeWidth = sw; gEdge.color = Color.argb((0x66 * al).toInt(), 255, 255, 255)
                c.drawRoundRect(l + sw / 2f, t + sw / 2f, r - sw / 2f, b - sw / 2f, max(0f, rad - sw / 2f), max(0f, rad - sw / 2f), gEdge)
            }
            return
        }
        val tint = config.glassTintPct.coerceIn(10, 100) / 100f
        val ia = (255 * al).toInt()
        gM.setScale(w, h); gM.postTranslate(l, t)
        // thin dark outer hairline so the glass still reads on light wallpapers
        val hl = dpf(0.5f)
        gEdge.strokeWidth = dpf(1f); gEdge.color = Color.argb((0x2E * al).toInt(), 0, 0, 0)
        c.drawRoundRect(l - hl, t - hl, r + hl, b + hl, rad + hl, rad + hl, gEdge)
        if (style == 1) {
            // LIQUID GLASS: clear tint + (Android 13+) ported Kyant0 highlight shader / older: diagonal sheen + specular band + bright refractive rim
            gBase.color = Color.argb((255 * tint * al).toInt(), 12, 12, 16)
            c.drawRoundRect(l, t, r, b, rad, rad, gBase)
            val hls = if (LiquidGlass.supported()) LiquidGlass.highlightShader() else null
            if (hls != null) {
                // Kyant0 Highlight.Default: additive 45° sheen whose intensity follows the rounded-rect SDF gradient
                hls.setFloatUniform("size", w, h)
                hls.setFloatUniform("cornerRadii", rad, rad, rad, rad)
                hls.setColorUniform("color", Color.WHITE)
                hls.setFloatUniform("angle", 0.7853982f)
                hls.setFloatUniform("falloff", 1f)
                gFx.shader = hls; gFx.alpha = (255 * 0.5f * al).toInt(); gFx.blendMode = android.graphics.BlendMode.PLUS
                c.save(); c.translate(l, t)
                c.drawRoundRect(0f, 0f, w, h, rad, rad, gFx)
                c.restore()
                gFx.shader = null; gFx.blendMode = null
            } else {
                gSheen.shader.setLocalMatrix(gM); gSheen.alpha = ia
                c.drawRoundRect(l, t, r, b, rad, rad, gSheen)
                gSpec.shader.setLocalMatrix(gM); gSpec.alpha = ia
                val inx = min(w, h) * 0.12f
                c.drawRoundRect(l + inx, t + h * 0.06f, r - inx, t + h * 0.52f, rad * 0.7f, rad * 0.7f, gSpec)
                val sw = max(dpf(1.1f), min(w, h) * 0.04f)
                gRim.strokeWidth = sw; gRim.shader.setLocalMatrix(gM); gRim.alpha = ia
                c.drawRoundRect(l + sw / 2f, t + sw / 2f, r - sw / 2f, b - sw / 2f, max(0f, rad - sw / 2f), max(0f, rad - sw / 2f), gRim)
            }
        } else {
            // FROST GLASS: milky grey tint + white veil + diffuse top glow + fine grain + soft uniform rim
            gBase.color = Color.argb((255 * tint * 0.9f * al).toInt(), 34, 34, 40)
            c.drawRoundRect(l, t, r, b, rad, rad, gBase)
            gMilk.color = Color.argb((0x38 * al).toInt(), 255, 255, 255)
            c.drawRoundRect(l, t, r, b, rad, rad, gMilk)
            gDiffuse.shader.setLocalMatrix(gM); gDiffuse.alpha = ia
            c.drawRoundRect(l, t, r, b, rad, rad, gDiffuse)
            gGrain.alpha = (0x2A * al).toInt()
            c.drawRoundRect(l, t, r, b, rad, rad, gGrain)
            gEdge.strokeWidth = dpf(1f); gEdge.color = Color.argb((0x73 * al).toInt(), 255, 255, 255)
            c.drawRoundRect(l + dpf(0.5f), t + dpf(0.5f), r - dpf(0.5f), b - dpf(0.5f), max(0f, rad - dpf(0.5f)), max(0f, rad - dpf(0.5f)), gEdge)
        }
    }
    private var winW = 0
    private var winH = 0
    private var running = false
    private var lastNs = 0L

    init {
        setWillNotDraw(false)
        clipChildren = false
        addView(lead); addView(trail); bubbles.asReversed().forEach { addView(it) }   // farthest first, so the nearest bubble sits on top when they overlap
        visibility = INVISIBLE
        configureSprings()
        // Record the DISPATCHED status-bar verdict every time one arrives. On this user's ROM the cached
        // rootWindowInsets always claims the status bar is hidden (useless), but the dispatches themselves are
        // truthful — so the poller below judges fullscreen state from these recorded verdicts only.
        if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { v, insets ->
            fsVerdictHidden = !insets.isVisible(WindowInsets.Type.statusBars())
            fsVerdictAt = SystemClock.uptimeMillis()
            v.onApplyWindowInsets(insets)
        }
    }

    // =====================================================================================================
    // Public API
    // =====================================================================================================

    fun setGeometry(holeWpx: Int, pillHpx: Int, screenWpx: Int, centerXpx: Int = -1, windowLeftPx: Int = 0, windowTopPx: Int = 0) {
        winTopPx = windowTopPx
        holeW = max(holeWpx, dp(18)); pillH = max(pillHpx, dp(12)); screenW = screenWpx
        anchorX = centerXpx; winLeftPx = windowLeftPx
        primary?.let { bindContents(it) }
        applyTargets()
        requestLayout()
    }

    fun bind(p0: IslandActivity?, s0: List<IslandActivity>) {
        rawPrimary = p0; rawExtras = s0.take(MAX_BUBBLES)
        if (p0 == null) endInput()
        val p = p0?.let { styled(it) }
        val old = primary
        primary = p; extras = rawExtras.map { styled(it) }
        if (p != null) {
            val isNew = old == null || old.id != p.id
            // ringing calls always auto-expand; apps the user picked in "Auto-expand for apps" do too.
            // Package names are matched case-insensitively: a few feed paths lowercase sbn.packageName,
            // while the picker stores the PackageManager's original casing.
            fun picked(pkg: String?) = pkg != null && config.autoExpandApps.any { it.equals(pkg, ignoreCase = true) }
            val autoExp = p.autoExpand || picked(p.packageName)
            val oldAutoExp = old != null && (old.autoExpand || picked(old.packageName))
            if (isNew) endInput()
            // a new activity (or a call that starts ringing) always brings a manually hidden pill back
            if (isNew || (old != null && autoExp && !oldAutoExp)) userHidden = false
            if (isNew) {
                mode = if (autoExp && p.expandable) Mode.EXPANDED else Mode.COMPACT
                if (config.autoExpandApps.isNotEmpty()) onAutoExpandDebug?.invoke(
                    "autoexp: pkg=${p.packageName} picked=${picked(p.packageName)} expandable=${p.expandable} -> ${if (autoExp && p.expandable) "expanded" else "compact"}")
                if (old != null) { sW.velocity += dpf(220f); sH.velocity += dpf(60f) }  // little "pulse" when switching
                if (p.kind == Kind.LIVE) flashAt = SystemClock.uptimeMillis()   // attention flash for a new notification / flashlight
                if (mode == Mode.EXPANDED) haptic(HapticFeedbackConstants.CONTEXT_CLICK)
            } else {
                if (mode == Mode.EXPANDED && (!p.expandable || (old!!.ringing && !p.ringing))) mode = Mode.COMPACT
                else if (mode == Mode.COMPACT && autoExp && p.expandable && !oldAutoExp) mode = Mode.EXPANDED
            }
            ensureCard(p)
            bindContents(p)
        }
        bindBubbles(extras)
        retintSurface(old != null && p != null)
        applyTargets()
    }

    fun expand() {
        val p = primary ?: return
        if (!p.expandable || mode == Mode.EXPANDED) return
        mode = Mode.EXPANDED; haptic(HapticFeedbackConstants.LONG_PRESS); applyTargets(); onExpandedChanged?.invoke(true)
    }

    fun collapse() {
        if (mode != Mode.EXPANDED) return
        endInput()
        mode = Mode.COMPACT; haptic(HapticFeedbackConstants.CONTEXT_CLICK); applyTargets(); onExpandedChanged?.invoke(false)
    }

    // =====================================================================================================
    // Content
    // =====================================================================================================

    private fun ensureCard(p: IslandActivity) {
        val fam = when (p.kind) { Kind.MEDIA -> 0; Kind.CALL -> 1; Kind.LIVE, Kind.RECORD, Kind.HOTSPOT -> 2; else -> -1 }
        if (fam == cardFamily) return
        card?.let { endInput(); removeView(it) }
        card = null; cardFamily = fam
        val act: (ActivityAction) -> Unit = { a -> onAction?.invoke(a) }
        card = when (fam) {
            0 -> MediaCard(context, act, showViz = config.showVisualizer, vizDp = config.visualizerDp.coerceIn(10, 48), realtime = config.realtimeVisualizer, vizPadDp = config.visualizerTopPadDp.coerceIn(0, 24))
            1 -> CallCard(context, act); 2 -> LiveCard(context, act); else -> null
        }
        card?.let { c -> c.onInput = { on -> inputMode = on; onInputMode?.invoke(on) }; addView(c, 0) }
    }

    private fun bindContents(p: IslandActivity) {
        leadSize = min(pillH - dp(12), dp(24)).coerceAtLeast(dp(14))
        // leading
        when {
            p.kind == Kind.MEDIA -> if (p.art != null) lead.setBitmap(p.art) else if (p.icon != null) lead.setDrawable(p.icon) else lead.setGlyph(Glyph.PLAY, p.accent)
            p.kind == Kind.LIVE && p.icon != null -> lead.setDrawable(p.icon)
            else -> lead.setGlyph(glyphFor(p), p.accent)
        }
        // trailing
        val now = SystemClock.elapsedRealtime()
        trailW = when {
            p.kind == Kind.MEDIA && config.showVisualizer -> { trail.setWave(p.accent, p.playing, config.realtimeVisualizer, (config.visualizerDp.coerceIn(10, 48)) / 22f, dp(config.visualizerTopPadDp.coerceIn(0, 24)).toFloat()); dp(config.visualizerDp.coerceIn(10, 48)) }
            p.kind == Kind.MEDIA -> { trail.setNone(); dp(4) }
            p.kind == Kind.CALL -> { trail.setWave(p.accent, true, config.realtimeVisualizer, 1f, dp(config.visualizerTopPadDp.coerceIn(0, 24)).toFloat()); dp(22) }
            p.hasChrono -> { val t = chronoText(p, now); trail.setText(t, legible(p.accent)); ceilW(max(trail.textWidth(t), trail.textWidth("00:00"))) }
            p.indeterminateProgress -> { trail.setRing(0f, p.accent, true); dp(22) }
            p.progress >= 0f -> { trail.setRing(p.progress, p.accent); dp(22) }
            !p.trailingText.isNullOrBlank() -> {
                // never wider than the pill can be; long Bluetooth names are shown in full up to that point
                val maxSide = (max(dp(120), screenW - dp(96)) - holeW) / 2
                val t = trail.fit(p.trailingText, (maxSide - dp(12)).coerceAtLeast(dp(40)).toFloat())
                trail.setText(t, legible(p.accent)); ceilW(trail.textWidth(t))
            }
            else -> { trail.setNone(); 0 }
        }
        val side = max(leadSize, trailW) + dp(10)
        val trimPx = dp(config.widthTrimDp)
        // The 34%-of-screen minimum shifts down with negative trim so the slider keeps working below it; never narrower than the camera hole.
        val desiredCompactW = max(max(holeW + 2 * side + trimPx, (screenW * 0.34f).toInt() + min(0, trimPx)), holeW)
        val safeMaxW = max(dp(120), screenW - dp(96))
        compactW = min(desiredCompactW, safeMaxW)
        card?.let { c ->
            if (p.expandable) {
                c.bind(p)
                c.measure(MeasureSpec.makeMeasureSpec(expandedW(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                cardH = c.measuredHeight
            }
        }
        requestLayout()
        scheduleTick()
    }

    /** Text on the pill must stay readable on pure black (AMOLED): lift dark / saturated accents (e.g. system blue) to a light tint. */
    private fun legible(c: Int): Int {
        val hsv = FloatArray(3); Color.colorToHSV(c, hsv)
        hsv[1] = min(hsv[1], 0.5f); hsv[2] = max(hsv[2], 0.97f)
        return Color.HSVToColor(hsv)
    }

    private fun ceilW(f: Float) = Math.ceil(f.toDouble()).toInt() + dp(2)

    private fun glyphFor(p: IslandActivity): Glyph = when (p.kind) {
        Kind.CALL -> Glyph.PHONE
        Kind.CHARGING -> Glyph.BOLT
        Kind.BLUETOOTH -> Glyph.BLUETOOTH
        Kind.RINGER -> if (p.title == "Ringer") Glyph.BELL else Glyph.BELL_OFF
        Kind.LIVE -> if (p.id == "torch") Glyph.TORCH else if (p.hasChrono) Glyph.TIMER else Glyph.LIVE
        Kind.RECORD -> Glyph.REC
        Kind.HOTSPOT -> Glyph.HOTSPOT
        Kind.MEDIA -> Glyph.PLAY
    }

    private fun chronoText(a: IslandActivity, now: Long) =
        if (a.chronoCountDown) Fmt.time(max(0L, a.chronoBase - now)) else Fmt.time(max(0L, now - a.chronoBase))

    private fun bindBubbles(list: List<IslandActivity>) {
        // Extra activity bubbles sit on the LEFT of the pill, away from Wi-Fi, cellular and battery indicators.
        // Each one is tappable to bring that activity to the front.
        list.forEachIndexed { i, a ->
            val b = bubbles[i]
            when {
                a.kind == Kind.MEDIA && a.art != null -> b.setBitmap(a.art)
                a.icon != null -> b.setDrawable(a.icon)
                else -> b.setGlyph(glyphFor(a), a.accent)
            }
        }
    }

    // ---- fixed anchor ----
    // In system mode the window manager applies a window's new position / size a frame before (or after) the new
    // content is drawn, so any window that moves or changes width while the pill is visible makes the pill jump
    // sideways for a frame. The visible window is therefore FULL SCREEN WIDTH, never moves and never changes width
    // (only its height follows the card), and the pill is drawn at the cutout's x inside it. That x is a constant.
    // Touches are not taken by this window (it is NOT_TOUCHABLE): a small invisible proxy window (see IslandWindow)
    // follows the pill's bounds and forwards touches here, so jitter in that window can never be seen.
    private var anchorX = -1
    private var winLeftPx = 0
    private fun pillOffsetPx(): Int = dp(config.xOffsetDp.coerceIn(-150, 150))
    /** Offset capped so the pill's centre can never be pushed off screen. */
    private fun cappedPillOffsetPx(): Int {
        val off = pillOffsetPx()
        if (anchorX >= 0 && screenW > 0) {
            val cap = (screenW / 2 - holeW / 2 - dp(12)).coerceAtLeast(0)
            return off.coerceIn(-cap, cap)
        }
        return off
    }
    private fun pillCx(): Float = if (anchorX >= 0) (anchorX - winLeftPx + cappedPillOffsetPx()).toFloat() + sDg.value else width / 2f + pillOffsetPx()
    /** Window-relative centre of the expanded card: always the cutout's own centre, so the card never shifts with the pill. */
    private fun cardCx(): Int = if (anchorX >= 0) anchorX - winLeftPx else width / 2
    private fun pillScreenCx(): Int = if (anchorX >= 0) anchorX + cappedPillOffsetPx() + sDg.value.roundToInt() else width / 2

    // ---- clock dodge: slide the compact pill right while it would touch the status-bar clock ----
    private val clockPaint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val clockFormat by lazy { android.text.format.DateFormat.getTimeFormat(context) }
    /** Right edge of the status-bar clock, estimated from the current time string at status-bar font size.
     *  Kept tight (bare text width + 4dp): the dodge must only engage when the clock genuinely touches the pill. */
    private fun clockRightPx(): Float {
        clockPaint.textSize = dpf(13.5f)
        return clockPaint.measureText(clockFormat.format(java.util.Date())) + dpf(4f)
    }
    /** Dodge offset the compact pill needs so its left edge clears the clock; 0 when clear / not applicable. */
    private fun updateDodgeTarget() {
        val active = config.dodgeClock && anchorX >= 0 && !lockHidden && !fullscreenHidden && !userHidden &&
            primary != null && mode != Mode.EXPANDED
        val want = if (!active) 0f else {
            val baseOff = cappedPillOffsetPx()
            val pillLeft = (anchorX + baseOff).toFloat() - compactW / 2f
            // prefer the REAL clock view's position measured by the SystemUI host; estimate only as fallback
            val clockRight = if (realClockRight >= 0) realClockRight.toFloat() else clockRightPx()
            val shift = clockRight + dp(1) - pillLeft   // move only when the clock actually touches the island
            // never push the pill's right edge off screen
            val room = (screenW - anchorX - baseOff - compactW / 2f - dp(8)).coerceAtLeast(0f)
            shift.coerceIn(0f, room)
        }
        if (sDg.target != want) { sDg.target = want; kick() }
    }

    /** Called whenever the bounds that should receive touches change. Rect is in screen x, window-relative y; null = none. */
    var onTouchBounds: ((android.graphics.Rect?) -> Unit)? = null

    fun touchBounds(): android.graphics.Rect? {
        val p = primary
        if (p == null && extras.isNotEmpty() && !userHidden && !suppressed && !lockHidden && !fullscreenHidden && config.enabled && anchorX >= 0) {
            // only the bubbles take touches; the folded pill over the camera does not
            val right = pillScreenCx() - holeW / 2
            val left = (bubbleCx(pillCx(), extras.size - 1) - bubbleW() / 2f - dp(6)).toInt() + (pillScreenCx() - pillCx().toInt())
            return android.graphics.Rect(left, (bubbleCy() - bubbleH() / 2f - dp(6)).toInt().coerceAtLeast(0), right, (bubbleCy() + bubbleH() / 2f + dp(6)).toInt())
        }
        if (p == null || suppressed || lockHidden || fullscreenHidden || !config.enabled || anchorX < 0) return null
        if (userHidden) {
            // small invisible swipe zone on the cutout so the pill can be brought back
            val half = hiddenHalfW()
            return android.graphics.Rect(pillScreenCx() - half, topPadPx(), pillScreenCx() + half, topPadPx() + pillH + dp(12))
        }
        val slop = dp(6)
        val expanded = mode == Mode.EXPANDED
        val w = if (expanded) expandedW() else compactW
        val h = if (expanded) max(cardH, dp(90)) else pillH
        val ccx = if (expanded) anchorX else pillScreenCx()
        var left = ccx - w / 2 - slop
        val right = ccx + w / 2 + slop
        // in stacked-island mode only the persistent bubble-only activities (Bluetooth) still take touch room
        val lastBubbleIdx = if (config.stackedIsland) extras.indexOfLast { it.bubbleOnly } else extras.size - 1
        if (!expanded && lastBubbleIdx >= 0) left = min(left, (bubbleCx(pillCx(), lastBubbleIdx) - bubbleW() / 2f - dp(6)).toInt() + (pillScreenCx() - pillCx().toInt()))
        val top = (if (expanded) expTop() else topPadPx().toFloat()).toInt()
        return android.graphics.Rect(left, top, right, top + h + slop)
    }

    /** Bubble center X: always one gap to the left of the pill's CURRENT left edge, so it never overlaps the expanded card. */
    private fun bubbleBaseW(): Float = if (primary == null) holeW.toFloat() else compactW.toFloat()
    /** Centre of the nearest bubble (one gap left of the pill's current left edge). */
    private fun bubbleFirstCx(pillCx: Float) = pillCx - max(sW.value, bubbleBaseW()) / 2f - dp(8) - bubbleW() / 2f

    /** Drawing room above the pill (top clearance slider): the window starts this far higher and everything shifts down by it. */
    private fun topPadPx(): Int = dp(config.topClearanceDp.coerceIn(0, 100))

    /** Bubble diameter and centre Y, from the bubble size / position sliders. */
    private fun bubbleD(): Float = (pillH + dp(config.bubbleSizeDp)).coerceAtLeast(dp(16)).toFloat()
    /** Bubble width / height (the size slider plus the extra width / height sliders); unequal values make the bubble a pill. */
    private fun bubbleW(): Float = (bubbleD() + dp(config.bubbleExtraWDp)).coerceAtLeast(dpf(10f))
    private fun bubbleH(): Float = (bubbleD() + dp(config.bubbleExtraHDp)).coerceAtLeast(dpf(10f))
    private fun bubbleCy(): Float = topPadPx() + pillH / 2f + dp(config.bubbleYOffsetDp)
    private fun bubbleXd(): Float = dp(config.bubbleXOffsetDp).toFloat()

    /**
     * Distance between bubble centres. Normally one bubble + gap; when the row would run into the clock (left part of the
     * status bar) the bubbles tuck behind one another, the nearest staying fully visible on top.
     */
    private fun bubbleStep(pillCx: Float): Float {
        val n = extras.size
        val normal = bubbleW() + dp(6)
        if (n <= 1) return normal
        val stacked = bubbleW() * 0.56f
        val want = normal + (stacked - normal) * sOv.value.coerceIn(0f, 1f)
        val room = bubbleFirstCx(pillCx) - (dpf(BUBBLE_CLOCK_SAFE_DP) - winLeftPx) - bubbleW() / 2f   // limit is a screen x; the view is window-relative
        return min(want, max(bubbleW() * 0.38f, room / (n - 1)))
    }

    /** Depth of bubble i in the stack: 1 for the nearest, smaller and dimmer further back (while stacked or decked). */
    private fun bubbleDepth(i: Int): Float = 1f - 0.08f * i * max(sOv.value, sDk.value).coerceIn(0f, 1f)

    /** In stacked-island mode the regular (non bubble-only) extras render as one full-size island behind the pill. */
    private fun stackedExtras(): List<IslandActivity> = if (config.stackedIsland) extras.filter { !it.bubbleOnly } else emptyList()

    /**
     * Centre of bubble i. Normally the bubbles sit side by side left of the pill; with the "stack" setting on they
     * slide behind the island instead, each one peeking out from behind the pill's left edge a little less than the
     * one in front of it (the pill surface draws over them via z order).
     */
    private fun bubbleCx(pillCx: Float, i: Int): Float {
        val spaced = bubbleFirstCx(pillCx) - i * (bubbleW() + dp(6))
        // deck mode: the cards slide out from behind the island's left edge, each fanned a little further left,
        // so they visibly pile on top of one another (ColorOS style) even when there is only one bubble
        val dk = sDk.value.coerceIn(0f, 1f)
        var cx = spaced
        if (dk > 0.001f) {
            val pillLeft = pillCx - max(sW.value, bubbleBaseW()) / 2f
            val peek = (bubbleW() * 0.55f - i * dpf(10f)).coerceAtLeast(dpf(4f))
            val fan = pillLeft + bubbleW() / 2f - peek
            cx += (fan - cx) * dk
        }
        val ov = sOv.value.coerceIn(0f, 1f)
        // "Tuck bubbles under the island" (and the older stack toggle) share this path: bubbles slide deep
        // underneath the pill's left edge, each keeping only a thin sliver visible (12dp, less further back).
        // The pill surface draws over them (negative z), so they genuinely sit UNDER the island.
        if ((config.stackIcons || config.bubbleOverlap) && ov > 0.001f) {
            val peek = (dpf(12f) - i * dpf(5f)).coerceAtLeast(dpf(2f))
            val tucked = pillCx - max(sW.value, bubbleBaseW()) / 2f + bubbleW() / 2f - peek
            cx += (tucked - cx) * ov * (1f - dk)
        }
        return cx + bubbleXd()
    }

    private fun expandedW() = min(screenW - dp(24), dp(config.cardWidthDp))

    // ---- periodic updates (chronometers, media progress) ----
    private val ticker = object : Runnable {
        override fun run() {
            val p = primary
            if (p == null || !isAttachedToWindow) return
            val now = SystemClock.elapsedRealtime()
            if (p.hasChrono && p.kind != Kind.CALL) trail.setText(chronoText(p, now), legible(p.accent))
            if (sP.value > 0.02f) card?.tick(p, now)
            if (primary != null) updateDodgeTarget()
            postDelayed(this, 500)
        }
    }
    private fun scheduleTick() { removeCallbacks(ticker); post(ticker) }

    // =====================================================================================================
    // Targets & animation
    // =====================================================================================================

    private fun configureSprings() {
        val sp = config.animSpeed.coerceIn(0.5f, 2f); val k = sp * sp
        sW.stiffness = 300f * k; sH.stiffness = 300f * k; sR.stiffness = 300f * k
        sP.stiffness = 260f * k; sP.dampingRatio = 1f
        sA.stiffness = 420f * k; sA.dampingRatio = 1f
        sBs.forEach { it.stiffness = 320f * k; it.dampingRatio = 0.62f }
        sOv.stiffness = 240f * k; sOv.dampingRatio = 0.8f
        sDk.stiffness = 280f * k; sDk.dampingRatio = 0.8f
        sDg.stiffness = 220f * k; sDg.dampingRatio = 0.86f
        sSt.stiffness = 260f * k; sSt.dampingRatio = 0.82f
        sTop.stiffness = 300f * k; sTop.dampingRatio = 0.86f
    }

    private fun applyTargets() {
        val p = primary
        // with no main activity the pill stays folded into the cutout, but persistent bubbles (Bluetooth) remain visible
        val hidden = (p == null && extras.isEmpty()) || suppressed || lockHidden || fullscreenHidden || !config.enabled || userHidden
        val expanded = !hidden && p != null && mode == Mode.EXPANDED
        val tw: Float; val th: Float; val tr: Float
        when {
            hidden || p == null -> { tw = holeW.toFloat(); th = pillH * 0.9f; tr = th / 2f }
            expanded -> { tw = expandedW().toFloat(); th = max(cardH, dp(90)).toFloat(); tr = min(dpf(44f), th / 2f) }
            else -> { tw = compactW.toFloat(); th = pillH.toFloat(); tr = th / 2f }
        }
        val grow = tw * th > sW.target * sH.target
        // slightly firmer spring on the way back, softer overshoot on the way out (feels like iOS);
        // with the iOS-motion toggle on, grow even bouncier to match the real island's pop
        val damp = if (grow) (if (config.iosMotion) 0.70f else 0.74f) else 0.84f
        sW.dampingRatio = damp; sH.dampingRatio = damp; sR.dampingRatio = 0.9f
        sW.target = tw; sH.target = th; sR.target = tr
        sTop.target = if (expanded) max(expTop(), topPadPx().toFloat()) else topPadPx().toFloat()
        sP.target = if (expanded) 1f else 0f
        sA.target = if (hidden) 0f else 1f
        if (!initialized) {
            initialized = true
            sW.snap(tw); sH.snap(th); sR.snap(tr); sTop.snap(sTop.target); sP.snap(sP.target); sA.snap(0f); sBs.forEach { it.snap(0f); it.target = 0f }
        }
        // the secondary bubble is only shown next to the compact pill; it fades out while the card is open.
        // Stacked-island mode: regular activities render as the stacked island behind the pill instead, and
        // only the persistent bubble-only activities (Bluetooth) stay as bubbles.
        sBs.forEachIndexed { i, sp -> sp.target = if (i < extras.size && !hidden && !expanded && !(config.stackedIsland && !extras[i].bubbleOnly)) 1f else 0f }
        sSt.target = if (!hidden && !expanded && stackedExtras().isNotEmpty()) 1f else 0f
        sOv.target = if (extras.size > BUBBLES_BEFORE_STACK || ((config.stackIcons || config.bubbleOverlap) && extras.isNotEmpty())) 1f else 0f
        if (expanded && deck) deck = false   // opening the card spreads the deck back out
        sDk.target = if (deck && !hidden && !expanded && extras.isNotEmpty()) 1f else 0f
        updateDodgeTarget()   // the compact pill may need to slide away from the status-bar clock
        if (!hidden && visibility != VISIBLE) visibility = VISIBLE
        syncWindow(false)
        kick()
    }

    private fun targetWinH() = max(sH.target.toInt(), pillH) + sTop.target.toInt() + dp(18)

    private fun syncWindow(settled: Boolean) {
        val th = targetWinH()
        val nh = if (settled) th else max(winH, th)
        winW = screenW   // fixed: the window never changes width or x
        if (nh != winH) {
            winH = nh
            lastSelfResizeAt = SystemClock.uptimeMillis()
            onSizeNeeded?.invoke(winW, nh)
        }
        onTouchBounds?.invoke(touchBounds())
    }

    private fun kick() {
        if (running) return
        running = true; lastNs = System.nanoTime(); postOnAnimation(frame)
    }

    private val frame = object : Runnable {
        override fun run() {
            val now = System.nanoTime(); val dt = (now - lastNs) / 1e9f; lastNs = now
            sW.step(dt); sH.step(dt); sR.step(dt); sTop.step(dt); sP.step(dt); sA.step(dt); sOv.step(dt); sDk.step(dt); sDg.step(dt); sSt.step(dt); sBs.forEach { it.step(dt) }
            applyVisuals()
            invalidate()
            if (sW.settled && sH.settled && sR.settled && sTop.settled && sP.settled && sA.settled && sOv.settled && sDk.settled && sDg.settled && sSt.settled && sBs.all { it.settled }) {
                running = false
                syncWindow(true)
                // Only the keyguard fully removes the view from drawing: an INVISIBLE view can stop receiving window
                // insets on some ROMs, which used to leave the island stuck hidden after a fullscreen app closed.
                if (sA.target == 0f && lockHidden) visibility = INVISIBLE
            } else postOnAnimation(this)
        }
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float { val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    private fun applyVisuals() {
        val p = sP.value.coerceIn(0f, 1f)
        val ca = 1f - smooth(0f, 0.35f, p)
        val xa = smooth(0.4f, 0.85f, p)
        lead.alpha = ca; trail.alpha = ca
        // PERF: fully hide the pill content when it can't be seen (collapsed into the cutout, swiped away,
        // fading) so every child animation loop (wave bars, visualizer) sees isShown == false and stops
        // redrawing instead of spinning at the display refresh rate on an invisible layer.
        val islandVisible = sA.value > 0.02f
        lead.visibility = if (ca <= 0.02f || !islandVisible) INVISIBLE else VISIBLE
        trail.visibility = if (ca <= 0.02f || !islandVisible) INVISIBLE else VISIBLE
        val c = card
        if (c != null) {
            c.alpha = xa; c.visibility = if (xa <= 0.01f) INVISIBLE else VISIBLE
            val s = 0.9f + 0.1f * xa; c.pivotX = c.width * config.animPivotPct.coerceIn(0, 100) / 100f; c.pivotY = 0f; c.scaleX = s; c.scaleY = s; c.translationY = sTop.value
        }
        bubbles.forEachIndexed { i, bubble ->
            val b = sBs[i].value
            val dp0 = bubbleDepth(i)
            bubble.translationZ = -(i + 1) * d   // always just under the pill surface: tucked bubbles peek out from behind it
            bubble.alpha = (b * (0.55f + 0.45f * dp0)).coerceIn(0f, 1f); bubble.scaleX = max(0f, b) * dp0; bubble.scaleY = max(0f, b) * dp0
            bubble.visibility = if (b <= 0.01f) INVISIBLE else VISIBLE
            val laidOutCx = pillCx() - compactW / 2f - dp(8) - pillH / 2f - i * (pillH + dp(6))
            bubble.translationX = bubbleCx(pillCx(), i) - laidOutCx  // follow the pill's left edge and the overlap spacing
            bubble.translationY = bubbleCy() - topPadPx() - pillH / 2f   // follow the bubble's vertical offset slider
        }
        alpha = sA.value.coerceIn(0f, 1f)
        // Liquid glass (Android 13+): the expanded card's content refracts through the island's rounded-rect
        // SDF (Kyant0/AndroidLiquidGlass lens) instead of being blurred; lead/trail keep the transition blur.
        val liquid = config.islandStyle == 1 && LiquidGlass.supported() && config.glassRefrHeightPct > 0 && config.glassRefrAmountPct > 0
        if (c != null && liquid) setGlassFx(c)
        if (config.blur && Build.VERSION.SDK_INT >= 31) {
            val bpx = if (config.islandStyle == 1) dpf(config.glassBlurDp.coerceIn(0, 32).toFloat()) else dpf(8f)
            setBlur(lead, (1f - ca) * bpx); setBlur(trail, (1f - ca) * bpx)
            if (c != null && !liquid) setBlur(c, (1f - xa) * bpx)
        }
    }

    private fun setBlur(v: View, px: Float) {
        if (Build.VERSION.SDK_INT < 31) return
        val r = px.toInt()
        if (v.tag == r) return
        v.tag = r
        v.setRenderEffect(if (r <= 0) null else RenderEffect.createBlurEffect(r.toFloat(), r.toFloat(), Shader.TileMode.CLAMP))
    }

    /** Kyant0/AndroidLiquidGlass refraction applied to the expanded card's content: pixels inside the island's
     *  refraction band bend along the rounded-rect SDF, with optional chromatic dispersion. The uniform `offset`
     *  maps the card's own coordinate space into island space. Tag-guarded so the effect is only rebuilt when
     *  geometry or sliders change. */
    private fun setGlassFx(v: View) {
        val w = shapeRect.width(); val h = shapeRect.height()
        if (w <= 0f || h <= 0f) return
        val minD = min(w, h)
        val refH = config.glassRefrHeightPct.coerceIn(0, 100) / 100f * minD * 0.5f
        val refA = config.glassRefrAmountPct.coerceIn(0, 100) / 100f * minD
        if (refH <= 0.5f || refA <= 0.5f) {
            if (v.tag != null) { v.tag = null; v.setRenderEffect(null) }
            return
        }
        val ab = config.glassAberrationPct.coerceIn(0, 100) / 100f
        val sh = (if (ab > 0f) LiquidGlass.dispersionShader() else LiquidGlass.refractionShader()) ?: return
        val ox = v.x - shapeRect.left; val oy = v.y - shapeRect.top
        val rad = min(sR.value, minD / 2f)
        val key = "lg${(refH * 2).toInt()}_${(refA * 2).toInt()}_${(ab * 100).toInt()}_${ox.toInt()}_${oy.toInt()}_${w.toInt()}_${h.toInt()}_${rad.toInt()}"
        if (v.tag == key) return
        v.tag = key
        sh.setFloatUniform("size", w, h)
        sh.setFloatUniform("offset", ox, oy)
        sh.setFloatUniform("cornerRadii", rad, rad, rad, rad)
        sh.setFloatUniform("refractionHeight", refH)
        sh.setFloatUniform("refractionAmount", -refA)
        sh.setFloatUniform("depthEffect", 1f)
        if (ab > 0f) sh.setFloatUniform("chromaticAberration", ab)
        v.setRenderEffect(RenderEffect.createRuntimeShaderEffect(sh, "content"))
    }

    // =====================================================================================================
    // Layout & drawing
    // =====================================================================================================

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = if (MeasureSpec.getMode(wSpec) == MeasureSpec.UNSPECIFIED) max(winW, compactW) else MeasureSpec.getSize(wSpec)
        val h = if (MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED) max(winH, pillH) else MeasureSpec.getSize(hSpec)
        setMeasuredDimension(w, h)
        lead.measure(MeasureSpec.makeMeasureSpec(leadSize, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(leadSize, MeasureSpec.EXACTLY))
        trail.measure(MeasureSpec.makeMeasureSpec(trailW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(pillH, MeasureSpec.EXACTLY))
        val bs = (min(bubbleW(), bubbleH()) * 0.58f).toInt()
        bubbles.forEach { it.measure(MeasureSpec.makeMeasureSpec(bs, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(bs, MeasureSpec.EXACTLY)) }
        card?.measure(MeasureSpec.makeMeasureSpec(expandedW(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(max(cardH, 1), MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val cx = pillCx().toInt()
        val left = cx - compactW / 2 + dp(10)
        val ly = (pillH - lead.measuredHeight) / 2 + topPadPx()
        lead.layout(left, ly, left + lead.measuredWidth, ly + lead.measuredHeight)
        val tr = cx + compactW / 2 - dp(10)
        trail.layout(tr - trail.measuredWidth, topPadPx(), tr, topPadPx() + pillH)
        bubbles.forEachIndexed { i, bubble ->
            val bx = cx - compactW / 2 - dp(8) - pillH - i * (pillH + dp(6))
            val by = (pillH - bubble.measuredHeight) / 2 + topPadPx()
            bubble.layout(bx + (pillH - bubble.measuredWidth) / 2, by, bx + (pillH + bubble.measuredWidth) / 2, by + bubble.measuredHeight)
        }
        card?.let { c -> val ex = expandedW(); c.layout(cardCx() - ex / 2, 0, cardCx() + ex / 2, c.measuredHeight) }
    }


    // ---- charging animation: battery-level energy fill, shimmer, rising sparks, pulsing bolt halo, outward ripples ----
    private val fxP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fxPath = Path()
    private val bRect = RectF()

    private fun chargePct(a: IslandActivity): Int = a.trailingText?.filter { it.isDigit() }?.toIntOrNull()?.coerceIn(0, 100) ?: 100

    private fun drawChargeFx(c: Canvas, a: IslandActivity, rad: Float) {
        val now = SystemClock.uptimeMillis()
        val l = shapeRect.left; val t = shapeRect.top; val r = shapeRect.right; val b = shapeRect.bottom
        val w = r - l; val h = b - t
        if (w <= 0f || h <= 0f) return
        val acc = a.accent
        val rgb = acc and 0x00FFFFFF
        val pct = chargePct(a)
        // 1) outward ripples (outside the pill)
        for (k in 0..1) {
            val ph = ((now + k * 700L) % 1400L) / 1400f
            val grow = dpf(7f) * ph
            fxP.style = Paint.Style.STROKE; fxP.strokeWidth = dpf(1.6f)
            fxP.color = ((((1f - ph) * 0.55f * 255).toInt()) shl 24) or rgb
            c.drawRoundRect(l - grow, t - grow * 0.4f, r + grow, b + grow, rad + grow, rad + grow, fxP)
        }
        c.save(); c.clipPath(shapePath)
        // 2) energy fill up to the battery level, with a living wave edge
        val fillX = l + w * (0.18f + 0.82f * (pct / 100f))
        fxPath.reset(); fxPath.moveTo(l, t)
        val amp = dpf(2.2f); val ph = now / 260.0
        fxPath.lineTo(fillX + amp, t)
        var y = t
        while (y <= b) { fxPath.lineTo(fillX + amp * kotlin.math.sin(ph + y / dpf(5f)).toFloat(), y); y += dpf(2f) }
        fxPath.lineTo(l, b); fxPath.close()
        fxP.style = Paint.Style.FILL; fxP.color = (0x3C shl 24) or rgb
        c.drawPath(fxPath, fxP)
        // 3) diagonal shimmer sweeping through
        val sh = ((now % 1700L) / 1700f)
        val sx = l - w * 0.3f + w * 1.6f * sh
        fxPath.reset(); fxPath.moveTo(sx, t); fxPath.lineTo(sx + dpf(16f), t); fxPath.lineTo(sx + dpf(16f) - h * 0.45f, b); fxPath.lineTo(sx - h * 0.45f, b); fxPath.close()
        fxP.color = 0x30FFFFFF; c.drawPath(fxPath, fxP)
        // 4) rising sparks
        for (i in 0 until 7) {
            val per = 1100L + i * 170L
            val f = ((now + i * 313L) % per) / per.toFloat()
            val px = l + w * (0.1f + 0.8f * (((i * 37) % 100) / 100f))
            val py = b - h * f
            fxP.color = (((1f - f) * 0.85f * 255).toInt() shl 24) or rgb
            c.drawCircle(px, py, dpf(1.1f + (i % 3) * 0.5f), fxP)
        }
        // 5) pulsing halo behind the bolt
        val lx = lead.x + lead.width / 2f; val ly = lead.y + lead.height / 2f
        val pu = 0.5f + 0.5f * kotlin.math.sin(now / 190.0).toFloat()
        fxP.color = ((0x30 + (0x40 * pu).toInt()) shl 24) or rgb
        c.drawCircle(lx, ly, min(lead.width, lead.height) * (0.62f + 0.22f * pu), fxP)
        c.restore()
        postInvalidateOnAnimation()
    }


    // ---- attention flash: two quick white flashes + an accent outline when a new notification / flashlight arrives ----
    private var flashAt = 0L
    private fun drawFlash(c: Canvas, rad: Float) {
        val e = SystemClock.uptimeMillis() - flashAt
        if (e > 1200L) { flashAt = 0L; return }
        val k = 1f - e / 1200f
        val a = (kotlin.math.abs(kotlin.math.sin(e / 1200f * Math.PI * 2.0)).toFloat() * k).coerceIn(0f, 1f)
        val col = (primary?.accent ?: Color.WHITE) and 0x00FFFFFF
        c.save(); c.clipPath(shapePath)
        fxP.style = Paint.Style.FILL; fxP.color = ((a * 0.42f * 255).toInt() shl 24) or 0x00FFFFFF
        c.drawRoundRect(shapeRect, rad, rad, fxP)
        c.restore()
        val g = dpf(2f)
        fxP.style = Paint.Style.STROKE; fxP.strokeWidth = dpf(2.2f); fxP.color = ((a * 255).toInt() shl 24) or col
        c.drawRoundRect(shapeRect.left - g, shapeRect.top - g, shapeRect.right + g, shapeRect.bottom + g, rad + g, rad + g, fxP)
        postInvalidateOnAnimation()
    }

    override fun dispatchDraw(canvas: Canvas) {
        // the compact pill sits at the offset position; while the card opens it glides back to the cutout's centre
        val cx = pillCx() + (cardCx() - pillCx()) * sP.value.coerceIn(0f, 1f)
        var w = max(0f, sW.value); var h = max(0f, sH.value); var rad = min(sR.value, min(w, h) / 2f)
        // iOS-style squash & stretch: the shell stretches along the axis it is moving in and squashes
        // across it, easing back to 1 as the springs settle (velocity is zero at rest).
        if (config.iosMotion) {
            val vw = abs(sW.velocity); val vh = abs(sH.velocity)
            val a = ((vw + vh * 0.5f) / dpf(1600f)).coerceIn(0f, 0.055f)
            if (a > 0.0015f) {
                val vertical = vh > vw * 1.3f
                val sx = if (vertical) 1f - a * 0.65f else 1f + a
                val sy = if (vertical) 1f + a else 1f - a * 0.65f
                w *= sx; h *= sy
                rad = min(rad, min(w, h) / 2f)
            }
        }
        // Animation origin: the pill grows out of the cutout's centre by default; the slider anchors the
        // growth at the left (0) or right (100) edge instead, for offset islands. Once the springs settle
        // the rect is identical for every origin, so only the motion changes, never the resting place.
        val f = config.animPivotPct.coerceIn(0, 100) / 100f
        val pivotX = cx - sW.target / 2f + sW.target * f
        shapeRect.set(pivotX - w * f, sTop.value, pivotX + w * (1f - f), sTop.value + h)
        shapePath.reset(); shapePath.addRoundRect(shapeRect, rad, rad, Path.Direction.CW)
        // Stacked-island mode: the next activity renders as a full-size island stacked BEHIND this one —
        // same shape, a touch narrower, peeking out below the pill's bottom edge (spring-animated).
        val stv = sSt.value.coerceIn(0f, 1f)
        if (primary != null && stv > 0.01f) {
            // size / horizontal / vertical sliders mirror the bubble sliders; the default look is a 6dp bottom peek
            val inx = (dpf(7f) + dpf(config.stackedSizeDp.coerceIn(-20, 40) * 0.5f)) * stv
            val peek = (dpf(6f) + dpf(config.stackedYOffsetDp.coerceIn(-60, 60).toFloat())) * stv
            val xoff = dpf(config.stackedXOffsetDp.coerceIn(-150, 150).toFloat()) * stv
            drawSurface(canvas, shapeRect.left + inx + xoff, shapeRect.top + peek, shapeRect.right - inx + xoff, shapeRect.bottom + peek, max(0f, rad - inx), stv, tintFor(stackedExtras().firstOrNull()))
        }
        if (primary != null) drawSurface(canvas, shapeRect.left, shapeRect.top, shapeRect.right, shapeRect.bottom, rad, 1f, surfaceCur)
        primary?.let { if (it.kind == Kind.CHARGING) drawChargeFx(canvas, it, rad) }
        if (flashAt != 0L) drawFlash(canvas, rad)
        super.dispatchDraw(canvas)
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val bi = bubbles.indexOfFirst { it === child }
        if (bi >= 0) {
            // each bubble paints its own surface right before its glyph, so overlapping bubbles stack cleanly
            val b = sBs[bi].value
            if (b > 0.01f) {
                val k = max(0f, b) * bubbleDepth(bi)
                val bcx = bubbleCx(pillCx(), bi)
                val bcy = bubbleCy()
                val hw = bubbleW() / 2f * k
                val hh = bubbleH() / 2f * k
                val rad = min(hw, hh)
                val ov = max(sOv.value, sDk.value).coerceIn(0f, 1f)   // tucked OR decked bubbles overlap: draw the separation edges
                if (ov > 0.02f && bi < extras.size - 1) {
                    // dark separation ring: this bubble looks cut out of the one tucked behind it
                    fxP.style = Paint.Style.STROKE; fxP.strokeWidth = dpf(2.2f)
                    fxP.color = ((0xB0 * ov * b.coerceIn(0f, 1f)).toInt() shl 24)
                    val g = dpf(1.1f)
                    bRect.set(bcx - hw - g, bcy - hh - g, bcx + hw + g, bcy + hh + g)
                    canvas.drawRoundRect(bRect, rad + g, rad + g, fxP)
                }
                drawSurface(canvas, bcx - hw, bcy - hh, bcx + hw, bcy + hh, rad, b, tintFor(extras.getOrNull(bi)))
                if (ov > 0.02f) {
                    // fine accent hairline so each bubble in the stack keeps its own colour
                    fxP.style = Paint.Style.STROKE; fxP.strokeWidth = dpf(1f)
                    fxP.color = ((0x73 * ov * b.coerceIn(0f, 1f)).toInt() shl 24) or ((extras.getOrNull(bi)?.accent ?: Color.WHITE) and 0x00FFFFFF)
                    bRect.set(bcx - hw, bcy - hh, bcx + hw, bcy + hh)
                    canvas.drawRoundRect(bRect, max(0f, rad - dpf(0.5f)), max(0f, rad - dpf(0.5f)), fxP)
                }
            }
            return super.drawChild(canvas, child, drawingTime)
        }
        canvas.save(); canvas.clipPath(shapePath)
        val r = super.drawChild(canvas, child, drawingTime)
        canvas.restore()
        return r
    }

    // =====================================================================================================
    // Touch: tap = open app, long-press / swipe-down = expand, swipe-up = collapse, swipe sideways = next activity
    // =====================================================================================================

    private var downX = 0f
    private var downY = 0f
    private var downOnBubble = false
    private var downBubble = -1
    private var longFired = false
    private val longPress = Runnable {
        if (mode == Mode.COMPACT && primary?.expandable == true && !downOnBubble) { longFired = true; expand() }
    }

    private fun hitShape(x: Float, y: Float): Boolean {
        return shapeRect.contains(x, y) || (x >= shapeRect.left - dp(6) && x <= shapeRect.right + dp(6) && y <= shapeRect.bottom + dp(6))
    }
    /** Index of the extra bubble under the touch, or -1. */
    private fun hitBubble(x: Float, y: Float): Int {
        val hw = bubbleW() / 2f + dp(6); val hh = bubbleH() / 2f + dp(6)
        for (i in extras.indices) {
            if (sBs[i].value < 0.5f) continue
            val dx = kotlin.math.abs(x - bubbleCx(pillCx(), i)); val dy = kotlin.math.abs(y - bubbleCy())
            if (dx <= hw && dy <= hh) return i
        }
        return -1
    }

    /**
     * When the card is open, a tap on anything that is not a real control (button, seek bar) belongs to the island itself and
     * opens the app. Taking the touch here, before the card's text rows / padding see it, makes the whole card behave the
     * same instead of only the text lines.
     */
    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked != MotionEvent.ACTION_DOWN || !isExpanded) return false
        val c = card ?: return false
        return !controlAt(c, e.x, e.y)
    }

    /** True if (x, y), given in [v]'s parent coordinates, is on a clickable control inside [v]. */
    private fun controlAt(v: View, x: Float, y: Float): Boolean {
        if (v.visibility != VISIBLE) return false
        var lx = x - v.left - v.translationX; var ly = y - v.top - v.translationY
        val sx = if (v.scaleX == 0f) 1f else v.scaleX; val sy = if (v.scaleY == 0f) 1f else v.scaleY
        lx = (lx - v.pivotX) / sx + v.pivotX; ly = (ly - v.pivotY) / sy + v.pivotY
        if (lx < 0f || ly < 0f || lx >= v.width || ly >= v.height) return false
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) if (controlAt(v.getChildAt(i), lx, ly)) return true
            return false
        }
        return v.isClickable || (v is SeekBarView && v.onSeek != null)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val p = primary
        if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { if (isExpanded && !inputMode && !config.stickyExpand) collapse(); return false }
        if (p == null) {
            // bubble-only state: a tap on a bubble (e.g. Bluetooth) peeks it
            if (suppressed || lockHidden || userHidden || sA.value < 0.5f) return false
            val slopB = ViewConfiguration.get(context).scaledTouchSlop
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downBubble = hitBubble(e.x, e.y); if (downBubble < 0) return false; downX = e.x; downY = e.y; return true }
                MotionEvent.ACTION_UP -> {
                    if (downBubble >= 0 && abs(e.x - downX) < slopB * 2 && abs(e.y - downY) < slopB * 2) {
                        haptic(HapticFeedbackConstants.CONTEXT_CLICK); extras.getOrNull(downBubble)?.let { onSwap?.invoke(it) }
                    }
                    downBubble = -1
                    return true
                }
            }
            return downBubble >= 0
        }
        if (suppressed || lockHidden) return false
        if (userHidden) return onHiddenTouch(e)
        if (sA.value < 0.5f) return false
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downBubble = hitBubble(e.x, e.y); downOnBubble = downBubble >= 0
                if (!downOnBubble && !hitShape(e.x, e.y)) return false
                downX = e.x; downY = e.y; longFired = false
                pivotX = pillCx(); pivotY = 0f
                animate().scaleX(0.965f).scaleY(0.965f).setDuration(110).start()
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                return true
            }
            MotionEvent.ACTION_MOVE -> if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) removeCallbacks(longPress)
            MotionEvent.ACTION_CANCEL -> { removeCallbacks(longPress); animate().scaleX(1f).scaleY(1f).setDuration(160).start() }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                animate().scaleX(1f).scaleY(1f).setDuration(200).start()
                if (longFired) return true
                val dx = e.x - downX; val dy = e.y - downY
                val vertical = abs(dy) > abs(dx)
                when {
                    downOnBubble && abs(dx) < slop * 2 && abs(dy) < slop * 2 -> { haptic(HapticFeedbackConstants.CONTEXT_CLICK); deck = false; extras.getOrNull(downBubble)?.let { onSwap?.invoke(it) } }
                    // swipe to clear: notification-backed activities only (compact: swipe up, open card: swipe sideways)
                    p.id.startsWith("live:") && !isExpanded && vertical && dy < -dp(22) -> { haptic(HapticFeedbackConstants.CONTEXT_CLICK); onClear?.invoke(p) }
                    p.id.startsWith("live:") && isExpanded && !vertical && abs(dx) > dp(70) -> { haptic(HapticFeedbackConstants.CONTEXT_CLICK); collapse(); onClear?.invoke(p) }
                    isExpanded && dy < -dp(26) && vertical -> collapse()
                    // deck: swipe down on a bubble piles every activity on top of one another (ColorOS style); swipe up spreads them back
                    deck && vertical && dy < -dp(22) -> { haptic(HapticFeedbackConstants.CONTEXT_CLICK); deck = false; applyTargets() }
                    downOnBubble && extras.isNotEmpty() && vertical && dy > dp(22) -> { haptic(HapticFeedbackConstants.CONTEXT_CLICK); deck = !deck; applyTargets() }
                    // toggle: swipe down on the MAIN island = next notification, swipe up = previous one —
                    // works with or without the stacked island (bubbles mode too). Live notifications keep
                    // swipe-up-to-clear, handled above.
                    !isExpanded && !downOnBubble && config.stackedSwipeCycle && extras.any { !it.bubbleOnly } && vertical && abs(dy) > dp(22) -> { haptic(HapticFeedbackConstants.CONTEXT_CLICK); onCycle?.invoke(if (dy > 0) 1 else -1) }
                    !isExpanded && !downOnBubble && dy > dp(22) && vertical -> expand()
                    // swipe sideways, either direction: hide the pill into the cutout (the same swipe on the cutout shows it again)
                    !isExpanded && abs(dx) > dp(40) && !vertical -> { haptic(HapticFeedbackConstants.CONTEXT_CLICK); userHidden = true; applyTargets() }
                    abs(dx) < slop * 2 && abs(dy) < slop * 2 -> {
                        if (config.tapExpands && !isExpanded && p.expandable) expand()
                        else if (isExpanded && config.stickyExpand) onOpen?.invoke(p)   // sticky: the card stays open, but the tap still opens the app
                        else { onOpen?.invoke(p); if (isExpanded) collapse() }
                    }
                }
                return true
            }
        }
        return true
    }

    /** Half width of the swipe zone while hidden: as wide as the pill was, so a swipe where the pill used to be is caught. */
    private fun hiddenHalfW(): Int = max(compactW / 2 + dp(10), holeW / 2 + dp(36))

    /** Touches while the pill is hidden by the user: swipe left (or tap) on the cutout zone shows it again. */
    private fun onHiddenTouch(e: MotionEvent): Boolean {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (abs(e.x - pillCx()) > hiddenHalfW() || e.y > pillH + dp(12)) return false
                downX = e.x; downY = e.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = e.x - downX; val dy = e.y - downY
                // any sideways swipe or a tap on the cutout zone brings the pill back
                if ((abs(dx) > dp(30) && abs(dx) > abs(dy)) || (abs(dx) < slop * 2 && abs(dy) < slop * 2)) {
                    haptic(HapticFeedbackConstants.CONTEXT_CLICK); userHidden = false; applyTargets()
                }
                return true
            }
        }
        return true
    }

    private fun haptic(kind: Int) {
        if (config.haptics) performHapticFeedback(kind, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refreshMonet(); requestApplyInsets(); scheduleTick(); removeCallbacks(fsPoller); post(fsPoller) }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(ticker); removeCallbacks(fsPoller); removeCallbacks(longPress); running = false }
}
