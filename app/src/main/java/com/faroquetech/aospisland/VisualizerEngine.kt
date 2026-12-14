package com.faroquetech.aospisland

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Real-time audio visualizer: captures the device's output mix FFT and exposes 5 band amplitudes (0..1).
 * Needs RECORD_AUDIO; unavailable combos (or a not-yet-granted permission) back off for 15 s and then retry,
 * so the bars recover automatically once capture becomes possible (e.g. after granting mic access).
 * The session idles out on its own after 8 s without a kick.
 */
object VisualizerEngine {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var viz: android.media.audiofx.Visualizer? = null
    @Volatile private var failedUntil = 0L
    @Volatile private var lastKick = 0L
    @Volatile private var lastError: String? = null
    private val buf = FloatArray(BANDS)   // PERF: reused capture buffer — no allocation per FFT (10x/s, forever)
    @Volatile private var amps: FloatArray? = null
    const val BANDS = 5

    fun available() = SystemClock.uptimeMillis() >= failedUntil

    /** Human-readable capture state for diagnostics: "ok (live)" while data flows, otherwise why not. */
    fun diagnose(): String {
        lastError?.let { return "failed: $it" }
        val a = amps ?: return "no data yet"
        return if (a.any { it > 0.02f }) "ok (live)" else "ok (no audio)"
    }

    /** Latest 5-band amplitudes, written into [out]; false when there is no live data this frame. */
    fun bands(out: FloatArray): Boolean {
        val a = amps ?: return false
        for (i in out.indices) out[i] = a[i.coerceAtMost(a.lastIndex)]
        return true
    }

    /** Kept called from drawing code while playing wave bars are visible; starts the capture on first use. */
    fun kick() {
        if (SystemClock.uptimeMillis() < failedUntil) return
        lastKick = SystemClock.uptimeMillis()
        synchronized(this) {
            if (viz == null) try {
                val v = android.media.audiofx.Visualizer(0)
                val listener = object : android.media.audiofx.Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: android.media.audiofx.Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                    override fun onFftDataCapture(v: android.media.audiofx.Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft == null || fft.size < 12) return
                        val n = fft.size / 2 - 1
                        val per = (n / BANDS).coerceAtLeast(1)
                        for (b in 0 until BANDS) {
                            var peak = 0f
                            for (i in b * per until minOf(n, (b + 1) * per)) {
                                val re = fft[2 * i].toFloat(); val im = fft[2 * i + 1].toFloat()
                                val m = kotlin.math.sqrt(re * re + im * im) / 128f
                                if (m > peak) peak = m
                            }
                            buf[b] = peak.coerceIn(0f, 1f)
                        }
                        amps = buf
                    }
                }
                // PERF: ~10 captures/s (max rate / 4) and a 512-point FFT — indistinguishable for 5 downsampled
                // bars, but a fraction of the native capture + JNI + compute work per second.
                v.setDataCaptureListener(listener, android.media.audiofx.Visualizer.getMaxCaptureRate() / 4, false, true)
                // A fresh Visualizer can come up already enabled (Android 15 keeps the native output-mix engine
                // active for a while); setCaptureSize is only legal while disabled, so size/enable just then and
                // fall back to the engine's default capture size otherwise.
                if (!v.enabled) {
                    try {
                        val range = android.media.audiofx.Visualizer.getCaptureSizeRange()
                        v.captureSize = range[1].coerceAtMost(512)
                    } catch (_: Throwable) { }
                    v.enabled = true
                }
                viz = v
                lastError = null
            } catch (t: Throwable) {
                lastError = t.message?.take(120) ?: t.javaClass.simpleName
                failedUntil = SystemClock.uptimeMillis() + 15000; viz = null
            }
        }
        main.removeCallbacks(idleStop)
        main.postDelayed(idleStop, 5000)
    }

    private val idleStop = Runnable {
        synchronized(this) { try { viz?.enabled = false; viz?.release() } catch (_: Throwable) { }; viz = null }
    }
}
