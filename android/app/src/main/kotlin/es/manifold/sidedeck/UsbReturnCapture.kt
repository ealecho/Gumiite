package es.manifold.sidedeck

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max

/**
 * Shared capture for a USB mixer's return: reads the stereo mix the mixer sends
 * back to the phone on USB input channels 1-2 (on the EP-136 K.O., its post-EQ,
 * post-fader, post-FX master mix).
 *
 * A single [AudioRecord] serves both [MixRecorder] and [BluetoothMonitor] so
 * recording and wireless monitoring can run at the same time without fighting
 * over the USB input device.
 */
object UsbReturnCapture {
    private const val TAG = "sidedeck"

    /** 20 ms at 48 kHz: fewer USB wakeups than 10 ms, smoother alongside BT A2DP. */
    private const val CHUNK_FRAMES = 960

    interface Consumer {
        /** Interleaved stereo floats (channels 1-2, raw level) for [frames] frames at [rate] Hz. */
        fun onAudio(stereo: FloatArray, frames: Int, rate: Int)

        /** Called if the USB capture stops unexpectedly (unplugged or read error). */
        fun onStopped(error: String)
    }

    data class StartResult(
        val ok: Boolean,
        val rate: Int = 48000,
        val channels: Int = 0,
        val device: String = "",
        val error: String = "",
    )

    private val consumers = CopyOnWriteArrayList<Consumer>()

    @Volatile private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var rate = 48000
    private var channels = 0
    private var deviceName = ""

    fun findUsbInput(am: AudioManager): AudioDeviceInfo? =
        am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }

    /** All of the device's input channels by index, widest that opens first. */
    @SuppressLint("MissingPermission") // checked by the caller
    private fun open(device: AudioDeviceInfo, rate: Int): AudioRecord? {
        val widest = max(
            device.channelCounts.maxOrNull() ?: 0,
            Integer.bitCount(device.channelIndexMasks.maxOrNull() ?: 0),
        )
        for (ch in listOf(widest, 8, 4, 2).filter { it in 2..16 }.distinct()) {
            for (src in listOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.DEFAULT)) {
                try {
                    val format = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(rate)
                        .setChannelIndexMask((1 shl ch) - 1)
                        .build()
                    val r = AudioRecord.Builder()
                        .setAudioSource(src)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(rate * ch * 4 * 2) // 2 s
                        .build()
                    if (r.state == AudioRecord.STATE_INITIALIZED) {
                        r.setPreferredDevice(device)
                        return r
                    }
                    r.release()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    @Synchronized
    fun attach(context: Context, consumer: Consumer): StartResult {
        if (running) {
            if (!consumers.contains(consumer)) consumers.add(consumer)
            return StartResult(ok = true, rate = rate, channels = channels, device = deviceName)
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val device = findUsbInput(am)
            ?: return StartResult(ok = false, error = "No USB audio input. Plug in the mixer first.")
        rate = device.sampleRates.firstOrNull { it == 48000 }
            ?: device.sampleRates.firstOrNull { it > 0 }
            ?: 48000
        val r = open(device, rate)
            ?: return StartResult(ok = false, error = "Could not open the mixer's USB input.")
        channels = r.channelCount
        deviceName = device.productName?.toString() ?: ""
        record = r
        consumers.clear()
        consumers.add(consumer)
        running = true
        try {
            r.startRecording()
        } catch (e: Exception) {
            running = false
            consumers.clear()
            record = null
            r.release()
            return StartResult(ok = false, error = "Could not start USB capture: ${e.message}")
        }
        val routed = r.routedDevice
        if (routed != null &&
            routed.type != AudioDeviceInfo.TYPE_USB_DEVICE &&
            routed.type != AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            Log.w(TAG, "usb return capture: routed to non-USB input ${routed.productName} (type ${routed.type}); aborting")
            running = false
            consumers.clear()
            record = null
            try { r.stop() } catch (_: Exception) {}
            r.release()
            return StartResult(
                ok = false,
                error = "Android routed capture to ${routed.productName} instead of the USB mixer.",
            )
        }
        Log.i(TAG, "usb return capture: ${channels}ch from ${routed?.productName ?: deviceName} (type ${routed?.type ?: -1}) @$rate")
        val recRef = r
        val chCount = channels
        val sampleRate = rate
        thread = Thread({ loop(recRef, chCount, sampleRate) }, "sidedeck-usb-in").apply { start() }
        return StartResult(ok = true, rate = rate, channels = channels, device = deviceName)
    }

    @Synchronized
    fun detach(consumer: Consumer) {
        consumers.remove(consumer)
        if (consumers.isEmpty() && running) {
            stopInternal()
        }
    }

    @Synchronized
    fun stopAll() {
        consumers.clear()
        if (running) {
            stopInternal()
        }
    }

    private fun stopInternal() {
        running = false
        val r = record
        record = null
        // Stop first so a blocking read() wakes up immediately.
        try { r?.stop() } catch (_: Exception) {}
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(1500) } catch (_: InterruptedException) {}
        }
        try { r?.release() } catch (_: Exception) {}
    }

    private fun loop(r: AudioRecord, channels: Int, rate: Int) {
        // Below USB playback (URGENT_AUDIO) so input never glitches the decks.
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {}
        val inBuf = FloatArray(CHUNK_FRAMES * channels)
        val stereo = FloatArray(CHUNK_FRAMES * 2)
        var stopError = ""
        try {
            while (running) {
                val got = r.read(inBuf, 0, inBuf.size, AudioRecord.READ_BLOCKING)
                if (got < 0) {
                    if (running) stopError = "The mixer's USB input stopped (error $got)."
                    break
                }
                if (got == 0) continue
                val n = got / channels
                if (n <= 0) continue
                for (i in 0 until n) {
                    stereo[i * 2] = inBuf[i * channels]
                    stereo[i * 2 + 1] = inBuf[i * channels + 1]
                }
                for (c in consumers) {
                    c.onAudio(stereo, n, rate)
                }
            }
        } catch (e: Exception) {
            if (running) stopError = "USB capture failed: ${e.message}"
        } finally {
            val unexpected = running && stopError.isNotEmpty()
            val snapshot = if (unexpected) consumers.toList() else emptyList()
            synchronized(this) {
                if (record === r) {
                    running = false
                    record = null
                    thread = null
                    consumers.clear()
                    try { r.stop() } catch (_: Exception) {}
                    try { r.release() } catch (_: Exception) {}
                }
            }
            if (unexpected) {
                Log.w(TAG, "usb return capture ended: $stopError")
                for (c in snapshot) c.onStopped(stopError)
            }
        }
    }
}
