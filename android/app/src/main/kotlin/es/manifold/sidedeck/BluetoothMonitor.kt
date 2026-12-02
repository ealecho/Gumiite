package es.manifold.sidedeck

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Routes a USB mixer's wet stereo return (via [UsbReturnCapture]) to a paired
 * Bluetooth A2DP / LE Audio speaker while [UsbPlayer] keeps sending decks A & B
 * to the USB mixer.
 *
 * Key safeguards:
 *  - Verifies [AudioTrack.getRoutedDevice] actually lands on Bluetooth both at
 *    start and on routing changes, so Android never silently loops the mixer's
 *    return back into the USB mixer (feedback) or blasts the phone speaker.
 *  - Applies real-time makeup gain (default +24 dB for the EP-136's ~-25 dB
 *    return) followed by a -0.3 dBFS peak limiter so FX peaks don't clip.
 *  - Smooths clock drift between the USB mixer and Bluetooth sink using an
 *    elastic ring buffer with inaudible (±0.4% max) linear resampling.
 */
object BluetoothMonitor {
    private const val TAG = "sidedeck"

    /** Output block size (20 ms at 48 kHz, matches UsbReturnCapture). */
    private const val BLOCK_FRAMES = 960

    /** Ring buffer capacity in frames (power of 2, ~680 ms at 48 kHz). */
    private const val RING_FRAMES = 32768
    private const val RING_MASK = RING_FRAMES - 1

    /** Target ring fill (~90 ms at 48 kHz) to absorb Bluetooth A2DP burst jitter without crackles. */
    private const val TARGET_FILL = 4320

    /** Peak limiter ceiling (-0.3 dBFS) and release per frame (~80 ms at 48 kHz). */
    private const val LIMIT_CEILING = 0.966f
    private const val LIMIT_RELEASE = 0.00026f

    private const val VERIFY_TIMEOUT_NS = 750_000_000L
    private const val MAX_STALLS = 200

    @Volatile private var running = false
    @Volatile private var targetGainDb = 24.0f
    @Volatile private var activeDeviceId = 0
    @Volatile private var activeDeviceName = ""
    @Volatile private var lastError = ""
    @Volatile private var stopListener: ((reason: String) -> Unit)? = null

    private var track: AudioTrack? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private var thread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Single-producer (USB capture) / single-consumer (BT playback) ring buffer.
    private val ringL = FloatArray(RING_FRAMES)
    private val ringR = FloatArray(RING_FRAMES)
    @Volatile private var writePos = 0L
    @Volatile private var readPos = 0L

    fun isBluetoothOutput(d: AudioDeviceInfo): Boolean {
        if (!d.isSink) return false
        if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return true
        if (Build.VERSION.SDK_INT >= 31) {
            if (d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                d.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            ) {
                return true
            }
        }
        return false
    }

    fun findBluetoothOutput(am: AudioManager): AudioDeviceInfo? {
        val bt = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isBluetoothOutput(it) }
        if (bt.isEmpty()) return null
        // Prefer classic A2DP or LE speaker over LE headset if more than one is connected.
        return bt.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            ?: if (Build.VERSION.SDK_INT >= 31) {
                bt.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER } ?: bt.first()
            } else {
                bt.first()
            }
    }

    fun deviceInfo(context: Context): Map<String, Any> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val d = findBluetoothOutput(am)
        return mapOf(
            "id" to (d?.id ?: 0),
            "name" to (d?.productName?.toString() ?: ""),
            "type" to (d?.type ?: 0),
        )
    }

    fun status(): Map<String, Any> = mapOf(
        "active" to running,
        "id" to activeDeviceId,
        "device" to activeDeviceName,
        "gainDb" to targetGainDb.toDouble(),
        "error" to lastError,
    )

    fun setStopListener(listener: ((reason: String) -> Unit)?) {
        stopListener = listener
    }

    fun setGainDb(db: Double) {
        targetGainDb = db.toFloat().coerceIn(0f, 36f)
    }

    private val consumer = object : UsbReturnCapture.Consumer {
        override fun onAudio(stereo: FloatArray, frames: Int, rate: Int) {
            if (!running) return
            var wp = writePos
            val rp = readPos
            // Single-writer discipline: never mutate readPos here. If the ring
            // is completely full, drop this block; the playback loop trims lag.
            if (wp - rp + frames >= RING_FRAMES) return
            for (i in 0 until frames) {
                val idx = wp.toInt() and RING_MASK
                ringL[idx] = stereo[i * 2]
                ringR[idx] = stereo[i * 2 + 1]
                wp++
            }
            writePos = wp
        }

        override fun onStopped(error: String) {
            failAsync(error)
        }
    }

    @Synchronized
    fun start(context: Context, gainDb: Double): Map<String, Any> {
        stop()
        setGainDb(gainDb)
        lastError = ""

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val bt = findBluetoothOutput(am)
            ?: return fail("No Bluetooth speaker connected. Pair and connect one first.")

        val capture = UsbReturnCapture.attach(context, consumer)
        if (!capture.ok) {
            return fail(capture.error)
        }

        val rate = capture.rate
        val t = buildTrack(rate, bt)
        if (t == null) {
            UsbReturnCapture.detach(consumer)
            return fail("Could not open Bluetooth audio output.")
        }

        val verifyErr = startAndVerify(t, bt)
        if (verifyErr != null) {
            try { t.stop() } catch (_: Exception) {}
            t.release()
            UsbReturnCapture.detach(consumer)
            return fail(verifyErr)
        }

        val routed = t.routedDevice ?: bt
        activeDeviceId = routed.id
        activeDeviceName = routed.productName?.toString()?.ifEmpty { bt.productName?.toString() ?: "Bluetooth" }
            ?: "Bluetooth"
        writePos = 0L
        readPos = 0L
        track = t
        running = true

        val rl = AudioRouting.OnRoutingChangedListener { router ->
            if (!running) return@OnRoutingChangedListener
            val nowRouted = router.routedDevice
            if (nowRouted != null && !isBluetoothOutput(nowRouted)) {
                Log.w(TAG, "bt monitor: routing left Bluetooth -> ${nowRouted.productName} (type ${nowRouted.type}); stopping")
                failAsync("Bluetooth speaker disconnected; stopped wireless output.")
            }
        }
        routingListener = rl
        t.addOnRoutingChangedListener(rl, mainHandler)

        Log.i(TAG, "bt monitor: started -> $activeDeviceName (type ${routed.type}) @$rate Hz, gain +${"%.1f".format(targetGainDb)} dB")
        val trackRef = t
        thread = Thread({ playLoop(trackRef, rate) }, "sidedeck-bt-out").apply { start() }
        return mapOf(
            "ok" to true,
            "id" to activeDeviceId,
            "device" to activeDeviceName,
            "gainDb" to targetGainDb.toDouble(),
            "error" to "",
        )
    }

    @Synchronized
    fun stop() {
        val wasRunning = running
        running = false
        UsbReturnCapture.detach(consumer)
        val t = track
        track = null
        val rl = routingListener
        routingListener = null
        if (t != null && rl != null) {
            try { t.removeOnRoutingChangedListener(rl) } catch (_: Exception) {}
        }
        try {
            t?.pause()
            t?.flush()
            t?.stop()
        } catch (_: Exception) {}
        val th = thread
        thread = null
        if (th != null && th !== Thread.currentThread()) {
            try { th.join(1000) } catch (_: InterruptedException) {}
        }
        try { t?.release() } catch (_: Exception) {}
        activeDeviceId = 0
        activeDeviceName = ""
        if (wasRunning) Log.i(TAG, "bt monitor: stopped")
    }

    /** Called if Bluetooth speaker is removed while monitoring. */
    fun onBluetoothDeviceRemoved(deviceId: Int) {
        if (!running) return
        if (activeDeviceId == 0 || activeDeviceId == deviceId) {
            failAsync("Bluetooth speaker disconnected.")
        }
    }

    private fun fail(message: String): Map<String, Any> {
        lastError = message
        Log.w(TAG, "bt monitor failed: $message")
        return mapOf("ok" to false, "id" to 0, "device" to "", "error" to message)
    }

    private fun failAsync(reason: String) {
        if (!running) return
        lastError = reason
        Thread({
            stop()
            val listener = stopListener ?: return@Thread
            mainHandler.post { listener(reason) }
        }, "sidedeck-bt-stop").start()
    }

    private fun buildTrack(rate: Int, bt: AudioDeviceInfo): AudioTrack? {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val bytesPerFrame = 2 * 4
        // Generous ~200 ms AudioTrack buffer absorbs Bluetooth A2DP scheduling bursts cleanly.
        val bufBytes = max(minBuf, bytesPerFrame * (rate / 5))
        return try {
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufBytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .build()
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                t.release()
                return null
            }
            if (!t.setPreferredDevice(bt)) {
                Log.w(TAG, "bt monitor: setPreferredDevice returned false for ${bt.productName}")
            }
            t
        } catch (e: Exception) {
            Log.e(TAG, "bt monitor buildTrack: $e")
            null
        }
    }

    private fun startAndVerify(t: AudioTrack, bt: AudioDeviceInfo): String? {
        val silence = ByteBuffer.allocateDirect(BLOCK_FRAMES * 2 * 4).order(ByteOrder.nativeOrder())
        return try {
            t.play()
            val deadline = System.nanoTime() + VERIFY_TIMEOUT_NS
            while (System.nanoTime() < deadline) {
                silence.position(0)
                if (t.write(silence, silence.capacity(), AudioTrack.WRITE_NON_BLOCKING) < 0) {
                    return "Bluetooth audio track refused to start."
                }
                if (t.playbackHeadPosition > 0) {
                    val routed = t.routedDevice
                    if (routed != null && !isBluetoothOutput(routed)) {
                        val name = routed.productName?.toString()?.ifEmpty { "another output" } ?: "another output"
                        return "Android routed playback to $name instead of ${bt.productName}. " +
                            "This phone may not support USB and Bluetooth audio at the same time."
                    }
                    return null
                }
                Thread.sleep(10)
            }
            "Bluetooth speaker did not start taking audio."
        } catch (e: Exception) {
            "Could not start Bluetooth output: ${e.message}"
        }
    }

    private fun playLoop(t: AudioTrack, rate: Int) {
        // Below UsbPlayer's URGENT_AUDIO so Bluetooth never disrupts the decks.
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {}

        val outBuf = ByteBuffer.allocateDirect(BLOCK_FRAMES * 2 * 4).order(ByteOrder.nativeOrder())
        val floats = outBuf.asFloatBuffer()
        var frac = 0.0
        var primed = false
        var env = 0f // click-free fade envelope (0..1) on start / recovery
        var lastL = 0f
        var lastR = 0f
        var smoothedFill = TARGET_FILL.toDouble()
        var currentGain = 10f.pow(targetGainDb / 20f)
        var limGain = 1f
        var rawPeak = 0f
        var starves = 0
        var stalls = 0
        var lastUnderruns = t.underrunCount
        var lastReport = System.nanoTime()

        while (running) {
            val wp = writePos
            var rp = readPos
            var avail = (wp - rp).toInt()

            // If Bluetooth stalled and latency grew past ~270 ms, jump back to target smoothly.
            if (avail > TARGET_FILL * 3) {
                rp = wp - TARGET_FILL
                readPos = rp
                frac = 0.0
                avail = TARGET_FILL
                smoothedFill = TARGET_FILL.toDouble()
                env = 0f
            }

            if (!primed) {
                if (avail < TARGET_FILL) {
                    Thread.sleep(5)
                    continue
                }
                primed = true
                frac = 0.0
                env = 0f
                smoothedFill = avail.toDouble()
            }

            // Smooth fill estimate and compute a tiny resampling ratio (±0.35% max)
            // so USB and Bluetooth clock drift never causes clicks or growing lag.
            smoothedFill += (avail - smoothedFill) * 0.04
            val err = smoothedFill - TARGET_FILL
            val step = (1.0 + err * 0.0000018).coerceIn(0.9965, 1.0035)
            val needed = (BLOCK_FRAMES * step).toInt() + 2

            val desiredGain = 10f.pow(targetGainDb / 20f)
            val gainStep = (desiredGain - currentGain) / BLOCK_FRAMES

            if (avail < needed) {
                // Capture starved momentarily: fade smoothly from last sample to silence (no pop)
                // and re-prime to TARGET_FILL before resuming.
                starves++
                for (i in 0 until BLOCK_FRAMES) {
                    val decay = if (i < 128) (1f - i / 128f) else 0f
                    floats.put(i * 2, lastL * decay)
                    floats.put(i * 2 + 1, lastR * decay)
                }
                lastL = 0f
                lastR = 0f
                primed = false
                env = 0f
                limGain = 1f
            } else {
                var pos = rp.toDouble() + frac
                for (i in 0 until BLOCK_FRAMES) {
                    val i0 = pos.toLong()
                    val f = (pos - i0).toFloat()
                    val idx0 = i0.toInt() and RING_MASK
                    val idx1 = (i0 + 1).toInt() and RING_MASK
                    var l = ringL[idx0] + (ringL[idx1] - ringL[idx0]) * f
                    var r = ringR[idx0] + (ringR[idx1] - ringR[idx0]) * f
                    val rawP = max(abs(l), abs(r))
                    if (rawP > rawPeak) rawPeak = rawP

                    currentGain += gainStep
                    l *= currentGain
                    r *= currentGain

                    // Stereo peak limiter (-0.3 dBFS), untouched below ceiling.
                    val peak = max(abs(l), abs(r))
                    if (peak * limGain > LIMIT_CEILING) {
                        limGain = LIMIT_CEILING / peak
                    } else if (limGain < 1f) {
                        limGain = min(1f, limGain + (1f - limGain) * LIMIT_RELEASE)
                    }
                    if (limGain < 1f) {
                        l *= limGain
                        r *= limGain
                    }
                    if (env < 1f) {
                        env = min(1f, env + (1f / 256f))
                        l *= env
                        r *= env
                    }
                    lastL = l
                    lastR = r
                    floats.put(i * 2, l)
                    floats.put(i * 2 + 1, r)
                    pos += step
                }
                val newRp = pos.toLong()
                frac = pos - newRp
                readPos = newRp
            }

            // Write full block to Bluetooth AudioTrack.
            var doneBytes = 0
            val totalBytes = BLOCK_FRAMES * 2 * 4
            while (running && doneBytes < totalBytes) {
                outBuf.position(doneBytes)
                val written = t.write(outBuf, totalBytes - doneBytes, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    Log.e(TAG, "bt monitor write error $written")
                    failAsync("Bluetooth audio output stopped (error $written).")
                    return
                }
                if (written == 0) {
                    if (++stalls >= MAX_STALLS) {
                        Log.e(TAG, "bt monitor stalled; stopping")
                        failAsync("Bluetooth speaker stopped taking audio.")
                        return
                    }
                    Thread.sleep(5)
                } else {
                    stalls = 0
                    doneBytes += written
                }
            }

            val now = System.nanoTime()
            if (now - lastReport > 5_000_000_000L) {
                lastReport = now
                val u = t.underrunCount
                val rawDb = if (rawPeak <= 1e-9f) -120.0 else 20 * kotlin.math.log10(rawPeak.toDouble())
                val deltaU = u - lastUnderruns
                if (deltaU > 0 || starves > 0) {
                    Log.w(TAG, "bt monitor: underrun x$deltaU starves=$starves fill=${"%.0f".format(smoothedFill)} rawPeak=${"%.1f".format(rawDb)}dB")
                } else {
                    Log.i(TAG, "bt monitor: ok fill=${"%.0f".format(smoothedFill)} rawPeak=${"%.1f".format(rawDb)}dB routed=${t.routedDevice?.productName}")
                }
                lastUnderruns = u
                starves = 0
                rawPeak = 0f
            }
        }
    }
}
