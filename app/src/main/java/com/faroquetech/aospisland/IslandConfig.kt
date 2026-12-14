package com.faroquetech.aospisland

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle

data class IslandConfig(
    val enabled: Boolean = false,
    /** false = overlay app mode, true = LSPosed / SystemUI mode (the overlay service stays off). */
    val systemMode: Boolean = false,
    /** Run the island inside SystemUI through the Zygisk module instead of LSPosed. */
    val zygiskMode: Boolean = false,
    val animSpeed: Float = 1f,
    val blur: Boolean = true,
    /** Island surface: 0 = solid black, 1 = liquid glass, 2 = frost glass, 3 = Material You (system dynamic colors), 4 = Adaptive (tinted by the current app / album art color). */
    val islandStyle: Int = 0,
    /** Glass opacity (10..100 %) for the glass styles: how strongly the dark tint covers what is behind the island. */
    val glassTintPct: Int = 55,
    /** Liquid glass (Android 13+): content blur radius in dp (Kyant0/AndroidLiquidGlass "blur radius" slider). */
    val glassBlurDp: Int = 12,
    /** Liquid glass: refraction depth, 0..100 % of half the island's short side (library "refraction height"). */
    val glassRefrHeightPct: Int = 20,
    /** Liquid glass: refraction amount, 0..100 % of the island's short side (library "refraction amount"). */
    val glassRefrAmountPct: Int = 20,
    /** Liquid glass: chromatic dispersion strength at the edges, 0..100 % (0 = plain refraction). */
    val glassAberrationPct: Int = 0,
    val haptics: Boolean = true,
    val yOffsetDp: Int = 0,
    /** Island horizontal offset from the cutout, in dp (negative = left). The expanded card stays centered on the cutout. */
    val xOffsetDp: Int = 0,
    /** Hairline border around the island surface in the AMOLED style. */
    val amoledBorder: Boolean = false,
    /** Animated waveform bars next to media (pill + media card). */
    val showVisualizer: Boolean = true,
    /** Drive the waveform bars with the device's audio output (real-time); falls back to animated bars when unavailable. */
    val realtimeVisualizer: Boolean = false,
    /** Width of the media visualizer in dp (also scales its bar amplitude in the compact pill). */
    val visualizerDp: Int = 22,
    /** Extra space above the visualizer bars: pushes the bars down inside the pill / media card (0..24 dp). */
    val visualizerTopPadDp: Int = 0,
    val widthTrimDp: Int = 0,
    val heightTrimDp: Int = 0,
    /** Width of the expanded card. */
    val cardWidthDp: Int = 330,
    /** Tap on the compact island expands it (long-press / swipe down always do). */
    val tapExpands: Boolean = true,
    val manualCutout: Boolean = false,
    val cutoutWdp: Int = 30,
    val cutoutHdp: Int = 30,
    val cutoutTopDp: Int = 12,
    val showMedia: Boolean = true,
    val showCalls: Boolean = true,
    val showLive: Boolean = true,
    /** System mode only: hide Android's own green call chip in the status bar while the island shows the call. */
    val hideNativeCallChip: Boolean = true,
    /** Screen recording shows in the island (red dot, timer, Stop). */
    val showRecord: Boolean = true,
    /** System mode only: hide Android's own red screen-record chip in the status bar while the island shows the recording. */
    val hideNativeRecordChip: Boolean = true,
    /** Downloads, uploads, installs and any other ongoing notification with a progress bar. */
    val showProgress: Boolean = true,
    /** Every ongoing notification (noisy: includes "app is running" style services). */
    val showAllOngoing: Boolean = false,
    /** Every regular (non-ongoing) app notification from the phone: Phone Link, Gemini, ChatGPT, YouTube, etc. */
    val showAllNotifications: Boolean = true,
    /** Verification codes open an island card with a Copy button (ported from the Samsung dynamic-island module). */
    val codeCards: Boolean = true,
    /** Copy a detected verification code to the clipboard as soon as it arrives (marked sensitive on Android 13+). */
    val autoCopyCode: Boolean = false,
    /** Delivery / parcel / ride / navigation wordings become staged cards driven by the built-in rule file. */
    val stageCards: Boolean = true,
    /** Read progress that apps only write as text ("73%", "12 MB / 40 MB") into the progress bar. */
    val textProgress: Boolean = true,
    /** System mode: no app (including newly installed ones) gets a notification icon in the status bar; the island/Now Bar carries it. */
    val hideAllStatusIcons: Boolean = true,
    val showCharging: Boolean = true,
    /** Flashlight on: shows an island activity with a one-tap "Turn off". */
    val showFlashlight: Boolean = true,
    val showBluetooth: Boolean = true,
    /** System mode only: hide Android's own Bluetooth status-bar icon; the island's Bluetooth bubble replaces it. */
    val hideNativeBluetoothIcon: Boolean = true,
    val showRinger: Boolean = true,
    val hideInLandscape: Boolean = true,
    val hideInFullscreen: Boolean = false,
    val startOnBoot: Boolean = true,
    /** Window type used in SystemUI mode: 2014 status bar panel, 2041 status bar additional, 2024 nav bar panel. */
    val windowType: Int = 2014,
    /** Packages allowed to show progress-only live activities (chronometers/navigation are always allowed). */
    val liveApps: Set<String> = emptySet(),
    /** Packages whose notifications make the island auto-expand into the card. */
    val autoExpandApps: Set<String> = emptySet(),
    /** Activities visible at once: the main pill plus (n - 1) small bubbles to its left. */
    val maxActivities: Int = 3,
    /** Tuck the activity bubbles into a stacked row instead of showing them side by side. */
    val stackIcons: Boolean = false,
    /** Let consecutive bubbles partially overlap each other (nearest on top) instead of sitting side by side. */
    val bubbleOverlap: Boolean = false,
    /** Regular activities render as one full-size island stacked behind the pill; vertical swipes switch activities. */
    val stackedIsland: Boolean = false,
    /** Stacked island size adjust in dp: shrinks/grows the stacked island relative to the pill (-20..40). */
    val stackedSizeDp: Int = 0,
    /** Stacked island horizontal offset in dp. */
    val stackedXOffsetDp: Int = 0,
    /** Stacked island vertical offset in dp (how far it peeks out below the pill; default look = 6dp peek). */
    val stackedYOffsetDp: Int = 0,
    /** When expanded, taps (on the island or anywhere else) never close it; only an upward swipe collapses it. */
    val stickyExpand: Boolean = false,
    /** Stacked island: vertical swipes on the pill switch to the next / previous notification instead of expanding. */
    val stackedSwipeCycle: Boolean = true,
    /** Slide the compact island sideways when it would touch the status-bar clock; slide back when clear. */
    val dodgeClock: Boolean = false,
    /** Extra bubble diameter in dp (0 = the bubbles match the pill's height). */
    val bubbleSizeDp: Int = 0,
    /** Horizontal / vertical offset in dp applied to every activity bubble. */
    val bubbleXOffsetDp: Int = 0,
    val bubbleYOffsetDp: Int = 0,
    /** Extra width / height in dp on top of the bubble size; unequal values stretch the bubble into a pill. */
    val bubbleExtraWDp: Int = 0,
    val bubbleExtraHDp: Int = 0,
    /** Extra drawing room (dp) above the island: the window grows upward so taller bubbles / a raised island are not clipped. */
    val topClearanceDp: Int = 0,
    /** iOS-style squash & stretch: the pill deforms along its motion and eases back as springs settle. */
    val iosMotion: Boolean = true,
    /** Horizontal origin of the island's grow/expand animation: 0 = from the left edge, 50 = centre, 100 = right. */
    val animPivotPct: Int = 50,
    /** Island shows a card with a live timer while any app is using the microphone or camera. */
    val showPrivacy: Boolean = true,
    /** Shima-style extra alerts: battery full, battery saver, do-not-disturb, rotation lock, no signal. */
    val extraAlerts: Boolean = true,
) {
    companion object {
        /** Shown in the app About screen and in the SystemUI hook log, to verify which build is really running. */
        val BUILD: String = BuildConfig.GIT_SHA
        /** Shown as the app version in About. */
        const val VERSION = "1.1"
        /** "Check for update" opens this link. Paste the real URL here (e.g. the Telegram post / release page); blank = button says "not set yet". */
        const val UPDATE_URL = ""
        /** "Donate with PayPal" opens this link (e.g. https://www.paypal.com/paypalme/yourname). Blank = the button says "coming soon". */
        const val DONATE_URL = "https://www.paypal.com/paypalme/OmarFaroque95"
        const val PREFS = "island_prefs"
        const val AUTHORITY = "com.faroquetech.aospisland.settings"

        fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun load(ctx: Context): IslandConfig = from(prefs(ctx).all)

        fun from(m: Map<String, Any?>): IslandConfig {
            val d = IslandConfig()
            fun b(k: String, def: Boolean) = (m[k] as? Boolean) ?: def
            fun i(k: String, def: Int) = (m[k] as? Number)?.toInt() ?: def
            fun f(k: String, def: Float) = (m[k] as? Number)?.toFloat() ?: def
            return IslandConfig(
                enabled = b("enabled", d.enabled), systemMode = b("systemMode", d.systemMode), zygiskMode = b("zygiskMode", d.zygiskMode),
                animSpeed = f("animSpeed", d.animSpeed).coerceIn(0.5f, 2f),
                blur = b("blur", d.blur), haptics = b("haptics", d.haptics),
                islandStyle = i("islandStyle", d.islandStyle).coerceIn(0, 4), glassTintPct = i("glassTintPct", d.glassTintPct).coerceIn(10, 100),
                glassBlurDp = i("glassBlurDp", d.glassBlurDp).coerceIn(0, 32),
                glassRefrHeightPct = i("glassRefrHeightPct", d.glassRefrHeightPct).coerceIn(0, 100),
                glassRefrAmountPct = i("glassRefrAmountPct", d.glassRefrAmountPct).coerceIn(0, 100),
                glassAberrationPct = i("glassAberrationPct", d.glassAberrationPct).coerceIn(0, 100),
                yOffsetDp = i("yOffsetDp", d.yOffsetDp), xOffsetDp = i("xOffsetDp", d.xOffsetDp).coerceIn(-150, 150),
                amoledBorder = b("amoledBorder", d.amoledBorder),
                showVisualizer = b("showVisualizer", d.showVisualizer), realtimeVisualizer = b("realtimeVisualizer", d.realtimeVisualizer),
                visualizerDp = i("visualizerDp", d.visualizerDp).coerceIn(10, 48), visualizerTopPadDp = i("visualizerTopPadDp", d.visualizerTopPadDp).coerceIn(0, 24),
                widthTrimDp = i("widthTrimDp", d.widthTrimDp),
                heightTrimDp = i("heightTrimDp", d.heightTrimDp), cardWidthDp = i("cardWidthDp", d.cardWidthDp), tapExpands = b("tapExpands", d.tapExpands),
                manualCutout = b("manualCutout", d.manualCutout),
                cutoutWdp = i("cutoutWdp", d.cutoutWdp), cutoutHdp = i("cutoutHdp", d.cutoutHdp), cutoutTopDp = i("cutoutTopDp", d.cutoutTopDp),
                showMedia = b("showMedia", d.showMedia), showCalls = b("showCalls", d.showCalls), showLive = b("showLive", d.showLive), hideNativeCallChip = b("hideNativeCallChip", d.hideNativeCallChip),
                showRecord = b("showRecord", d.showRecord), hideNativeRecordChip = b("hideNativeRecordChip", d.hideNativeRecordChip),
                showProgress = b("showProgress", d.showProgress), showAllOngoing = b("showAllOngoing", d.showAllOngoing),
                showAllNotifications = b("showAllNotifications", d.showAllNotifications),
                codeCards = b("codeCards", d.codeCards), autoCopyCode = b("autoCopyCode", d.autoCopyCode),
                stageCards = b("stageCards", d.stageCards), textProgress = b("textProgress", d.textProgress),
                hideAllStatusIcons = b("hideAllStatusIcons", d.hideAllStatusIcons),
                showCharging = b("showCharging", d.showCharging), showFlashlight = b("showFlashlight", d.showFlashlight), showBluetooth = b("showBluetooth", d.showBluetooth), hideNativeBluetoothIcon = b("hideNativeBluetoothIcon", d.hideNativeBluetoothIcon), showRinger = b("showRinger", d.showRinger),
                hideInLandscape = b("hideInLandscape", d.hideInLandscape), hideInFullscreen = b("hideInFullscreen", d.hideInFullscreen),
                startOnBoot = b("startOnBoot", d.startOnBoot),
                windowType = i("windowType", d.windowType),
                maxActivities = i("maxActivities", d.maxActivities).coerceIn(2, 5), stackIcons = b("stackIcons", d.stackIcons),
                bubbleOverlap = b("bubbleOverlap", d.bubbleOverlap), stackedIsland = b("stackedIsland", d.stackedIsland),
                stackedSizeDp = i("stackedSizeDp", d.stackedSizeDp).coerceIn(-20, 40),
                stackedXOffsetDp = i("stackedXOffsetDp", d.stackedXOffsetDp).coerceIn(-150, 150),
                stackedYOffsetDp = i("stackedYOffsetDp", d.stackedYOffsetDp).coerceIn(-60, 60),
                stickyExpand = b("stickyExpand", d.stickyExpand), stackedSwipeCycle = b("stackedSwipeCycle", d.stackedSwipeCycle),
                dodgeClock = b("dodgeClock", d.dodgeClock),
                bubbleSizeDp = i("bubbleSizeDp", d.bubbleSizeDp).coerceIn(-20, 40), bubbleXOffsetDp = i("bubbleXOffsetDp", d.bubbleXOffsetDp).coerceIn(-150, 150),
                bubbleYOffsetDp = i("bubbleYOffsetDp", d.bubbleYOffsetDp).coerceIn(-60, 60),
                bubbleExtraWDp = i("bubbleExtraWDp", d.bubbleExtraWDp).coerceIn(-60, 120), bubbleExtraHDp = i("bubbleExtraHDp", d.bubbleExtraHDp).coerceIn(-60, 120),
                topClearanceDp = i("topClearanceDp", d.topClearanceDp).coerceIn(0, 100),
                iosMotion = b("iosMotion", d.iosMotion), animPivotPct = i("animPivotPct", d.animPivotPct).coerceIn(0, 100),
                showPrivacy = b("showPrivacy", d.showPrivacy), extraAlerts = b("extraAlerts", d.extraAlerts),
                liveApps = (m["liveApps"] as? Collection<*>)?.filterIsInstance<String>()?.toSet() ?: d.liveApps,
                autoExpandApps = (m["autoExpandApps"] as? Collection<*>)?.filterIsInstance<String>()?.toSet() ?: d.autoExpandApps,
            )
        }

        fun toBundle(m: Map<String, Any?>): Bundle = Bundle().apply {
            for ((k, v) in m) when (v) {
                is Boolean -> putBoolean(k, v)
                is Int -> putInt(k, v)
                is Float -> putFloat(k, v)
                is String -> putString(k, v)
                is Set<*> -> putStringArrayList(k, ArrayList(v.filterIsInstance<String>()))
            }
        }

        @Suppress("DEPRECATION")
        fun fromBundle(b: Bundle?): IslandConfig {
            if (b == null) return IslandConfig()
            val m = HashMap<String, Any?>()
            for (k in b.keySet()) m[k] = b.get(k)
            return from(m)
        }
    }
}
