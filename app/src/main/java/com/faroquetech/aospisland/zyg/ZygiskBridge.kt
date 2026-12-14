package com.faroquetech.aospisland.zyg

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.faroquetech.aospisland.IslandConfig
import com.faroquetech.aospisland.IslandRuntime
import com.faroquetech.aospisland.IslandWindow
import com.faroquetech.aospisland.NotificationSource
import com.faroquetech.aospisland.VisualizerEngine

/**
 * Zygisk entry point (loaded by the native module inside the SystemUI process, no LSPosed needed).
 *
 * Runs the island window in SystemUI using the same app-side runtime as overlay mode, and drives the
 * screen-recording live activity straight from SystemUI's own RecordingController through its public
 * callback API and the UPDATE_STATE broadcast, so no method hooking is required at all.
 *
 * What Zygisk mode provides: the island window and the system screen-recording activity (timer, Stop).
 * The notification-backed activities (calls, media, timers) still need the LSPosed hook or overlay mode.
 */
object ZygiskBridge {
    private const val TAG = "AOSPIslandZygisk"
    private const val UPDATE_STATE_ACTION = "com.android.systemui.screenrecord.UPDATE_STATE"
    private const val EXTRA_STATE = "extra_state"
    private const val RECORDING_SERVICE = "com.android.systemui.screenrecord.RecordingService"
    private const val ACTION_STOP = "com.android.systemui.screenrecord.STOP"

    private val main = Handler(Looper.getMainLooper())
    private var runtime: IslandRuntime? = null
    private var lastType = -1
    private var started = false
    private var receiverRegistered = false
    private var controllerHooked = false
    private var vizProbe: Runnable? = null
    @Volatile private var controller: Any? = null
    private val providerUri: Uri = Uri.parse("content://${IslandConfig.AUTHORITY}")
    private val configUri: Uri = Uri.parse("content://${IslandConfig.AUTHORITY}/config")

    /** Called reflectively by the Zygisk native module once the SystemUI Application exists. */
    @JvmStatic
    fun enter(app: Application) {
        synchronized(this) { if (started) return; started = true }
        report(app, "Zygisk injection ok, starting in 4s")
        main.postDelayed({ try { apply(app) } catch (t: Throwable) { report(app, "ERROR apply: $t") } }, 4000)
        app.contentResolver.registerContentObserver(configUri, false, object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) { try { apply(app) } catch (t: Throwable) { report(app, "ERROR apply: $t") } }
        })
    }

    private fun report(a: Application, msg: String) {
        Log.i(TAG, msg)
        try { a.contentResolver.call(providerUri, "hello", msg, null) } catch (ignored: Throwable) { }
    }

    private fun readConfig(a: Application): IslandConfig = try {
        val b = a.contentResolver.call(providerUri, "get", null, null)
        if (b != null) IslandConfig.fromBundle(b) else IslandConfig(enabled = true, systemMode = true)
    } catch (t: Throwable) { Log.e(TAG, "config read failed: $t"); IslandConfig(enabled = false, systemMode = true) }

    private fun apply(a: Application) {
        val cfg = readConfig(a)
        val want = cfg.enabled && cfg.zygiskMode && !cfg.systemMode
        vizProbe?.let { main.removeCallbacks(it) }
        vizProbe = null
        val old = runtime
        if (old != null && (!want || cfg.windowType != lastType)) { old.stop(); runtime = null }
        if (!want) {
            report(a, "Zygisk idle: enabled=${cfg.enabled}, zygiskMode=${cfg.zygiskMode}, systemMode=${cfg.systemMode}")
            return
        }
        var nr = runtime
        if (nr == null) {
            lastType = cfg.windowType
            nr = IslandRuntime(a, IslandWindow(a, cfg.windowType, true), null, cfg)
            runtime = nr
            nr.start()
            report(a, "Zygisk island window attached (layer ${cfg.windowType})")
        } else {
            nr.applyConfig(cfg)
        }
        val n = nr.notifications
        nr.window.view.onAutoExpandDebug = { msg -> report(a, msg) }
        n.systemRecordStop = { stopRecording(a) }
        hookRecording(a, n)
        // keep the app's module-status line updated with the visualizer capture state while the real-time toggle is on
        if (cfg.realtimeVisualizer) {
            val probe = object : Runnable {
                override fun run() {
                    try { VisualizerEngine.kick(); report(a, "visualizer: " + VisualizerEngine.diagnose()) } catch (ignored: Throwable) { }
                    main.postDelayed(this, 20000)
                }
            }
            vizProbe = probe
            main.postDelayed(probe, 2500)
        }
    }

    /** Screen-recording state without any method hooking: public callback + UPDATE_STATE broadcast. */
    private fun hookRecording(a: Application, n: NotificationSource) {
        registerStateReceiver(a, n)
        if (controllerHooked) return
        val c = findController(a) ?: run { report(a, "RecordingController not reachable; broadcast state only"); return }
        controller = c
        controllerHooked = true
        try {
            val cbIf = Class.forName("com.android.systemui.screenrecord.RecordingController\$RecordingStateChangeCallback", false, c.javaClass.classLoader)
            val proxy = java.lang.reflect.Proxy.newProxyInstance(cbIf.classLoader, arrayOf(cbIf)) { _, m, _ ->
                when (m.name) {
                    "onCountdown" -> main.post { try { n.systemRecordingCountdown() } catch (ignored: Throwable) { } }
                    "onRecordingStart" -> main.post { try { n.systemRecordingStarted(SystemClock.elapsedRealtime()) } catch (ignored: Throwable) { } }
                    "onRecordingEnd" -> main.post { try { n.finishRecording() } catch (ignored: Throwable) { } }
                }
                null
            }
            c.javaClass.methods.first { it.name == "addCallback" }.invoke(c, proxy)
            if ((c.javaClass.methods.firstOrNull { it.name == "isRecording" }?.invoke(c) as? Boolean) == true) {
                n.systemRecordingStarted(SystemClock.elapsedRealtime())
            }
            report(a, "RecordingController callback registered (island mirrors the system pill)")
        } catch (t: Throwable) { Log.e(TAG, "callback registration failed: $t") }
    }

    private fun registerStateReceiver(a: Application, n: NotificationSource) {
        if (receiverRegistered) return
        receiverRegistered = true
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action != UPDATE_STATE_ACTION) return
                val state = i.getBooleanExtra(EXTRA_STATE, false)
                main.post { try { if (state) n.systemRecordingStarted(SystemClock.elapsedRealtime()) else n.finishRecording() } catch (ignored: Throwable) { } }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(r, IntentFilter(UPDATE_STATE_ACTION), Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") a.registerReceiver(r, IntentFilter(UPDATE_STATE_ACTION))
            Log.i(TAG, "UPDATE_STATE receiver registered")
        } catch (t: Throwable) { Log.e(TAG, "receiver registration failed: $t") }
    }

    /**
     * RecordingController is a Dagger @SysUISingleton, so walk the component graph from SystemUIFactory:
     * look for a zero-arg getter returning it, following only subcomponent-looking getters, with a budget.
     */
    private fun findController(a: Application): Any? {
        val cl = a.classLoader
        val ctrlCls = try { Class.forName("com.android.systemui.screenrecord.RecordingController", false, cl) } catch (_: Throwable) { return null }
        val factory = try {
            Class.forName("com.android.systemui.SystemUIFactory", false, cl).getMethod("getInstance").invoke(null) ?: return null
        } catch (t: Throwable) { Log.w(TAG, "SystemUIFactory unreachable: $t"); return null }
        val root = try { factory.javaClass.methods.first { it.name == "getRootComponent" }.invoke(factory) } catch (t: Throwable) {
            Log.w(TAG, "root component unreachable: $t"); return null
        }
        val visited = HashSet<Any>()
        var budget = 40
        fun scan(obj: Any?): Any? {
            if (obj == null || budget-- <= 0 || !visited.add(obj)) return null
            for (m in obj.javaClass.declaredMethods) {
                if (m.parameterCount == 0 && m.returnType == ctrlCls) {
                    return try { m.isAccessible = true; m.invoke(obj) } catch (_: Throwable) { null }
                }
            }
            for (m in obj.javaClass.declaredMethods) {
                val rt = m.returnType.name
                if (m.parameterCount != 0 || !rt.startsWith("com.android.systemui.") || !rt.contains("Component")) continue
                val next = try { m.isAccessible = true; m.invoke(obj) } catch (_: Throwable) { null } ?: continue
                scan(next)?.let { return it }
            }
            return null
        }
        return scan(root)
    }

    /** Island Stop: SystemUI's real stopRecording(); fall back to RecordingService's STOP action. */
    private fun stopRecording(a: Application) {
        val c = controller
        if (c != null) {
            val m = c.javaClass.methods.firstOrNull { it.name == "stopRecording" }
            if (m != null) {
                try {
                    m.isAccessible = true
                    if (m.parameterTypes.isNotEmpty() && m.parameterTypes[0] == Int::class.javaPrimitiveType) m.invoke(c, 0) else m.invoke(c)
                    return
                } catch (t: Throwable) { Log.e(TAG, "stopRecording failed: $t") }
            }
        }
        try {
            a.startService(Intent().setClassName("com.android.systemui", RECORDING_SERVICE).setAction(ACTION_STOP))
        } catch (t: Throwable) { Log.e(TAG, "recorder service stop failed: $t") }
    }
}
