package com.hkfuertes.shairport

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.roundToInt

/**
 * Shairport's metadata over loopback UDP ([port]). When [Prefs.linkedVolume], Shairport ignores volume
 * control (full-scale PCM) and `ssnc/pvol` sets STREAM_MUSIC, which the audio tap's app and the
 * sender follow. Play state (`snam`, `pbeg`, `pend`, `disc`) goes to [EngineStatus]; the track
 * comes from Shairport's metadata hub (Engine.nowPlaying): AirPlay 2 senders now send it as a plist.
 */
class VolumeSync(private val context: Context, private val localVolume: (Int, Int) -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val preferences = Prefs.get(context)
    // Sender updates and system broadcasts share the main queue, not the metadata hub's clock.
    private val main = Handler(Looper.getMainLooper())
    private val changes = Changes(audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
            if (stream != AudioManager.STREAM_MUSIC) return
            // Read the current index: a delayed broadcast's extras can describe an obsolete change.
            val index = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val changed = changes.observe(index)
            if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Volume music observed=$index changed=$changed")
            if (changed && Prefs.linkedVolume(preferences)) {
                localVolume(index, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            }
        }
    }
    // IPv4 on purpose: getLoopbackAddress() is ::1 on Android, Shairport sends to 127.0.0.1.
    private val socket = DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

    /** Loopback UDP port Shairport must send its metadata to. */
    val port: Int = socket.localPort

    fun start() {
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Listening for Shairport metadata on 127.0.0.1:$port")
        Thread(::listen, "airplay-metadata").start()
    }

    fun stop() {
        socket.close()
        context.unregisterReceiver(receiver)
        main.removeCallbacksAndMessages(null)
    }

    private fun listen() {
        val buffer = ByteArray(4096)
        val packet = DatagramPacket(buffer, buffer.size)
        while (true) {
            try {
                socket.receive(packet)
            } catch (error: IOException) {
                if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Metadata listener ended closed=${socket.isClosed}: ${error.message}")
                return
            }
            if (packet.length < 8) continue
            val code = String(buffer, 4, 4, Charsets.US_ASCII)
            val data = String(buffer, 8, packet.length - 8, Charsets.UTF_8)
            when (String(buffer, 0, 4, Charsets.US_ASCII) + "/" + code) {
                "ssnc/pvol" -> data.substringBefore(',').toDoubleOrNull()?.takeIf { it.isFinite() }?.let { volume ->
                    main.post { if (!socket.isClosed) applySenderVolume(volume) }
                }
                // Play state and track for the status (settings screen, GET_STATUS).
                "ssnc/snam" -> EngineStatus.senderName(data)
                "ssnc/pbeg" -> {
                    if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Metadata playback event=$code")
                    EngineStatus.playing(true)
                }
                "ssnc/pend", "ssnc/disc" -> {
                    if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Metadata playback event=$code")
                    EngineStatus.playing(false)
                }
            }
        }
    }

    private fun applySenderVolume(airplayVolume: Double) {
        val linked = Prefs.linkedVolume(preferences)
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Volume received AirPlay db=$airplayVolume linked=$linked")
        if (!linked) return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val index = toIndex(airplayVolume, max)
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Volume AirPlay -> Android db=$airplayVolume target=$index/$max current=$current")
        changes.applied(index)
        if (current != index) {
            // Record the origin before Android can broadcast the resulting volume change.
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, AudioManager.FLAG_SHOW_UI)
            changes.applied(audio.getStreamVolume(AudioManager.STREAM_MUSIC)) // includes Android's volume limits
        }
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Volume Android observed=${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}/$max after AirPlay target=$index")
    }

    /** Only accessed on the main queue; system echoes never become sender commands. */
    internal class Changes(private var index: Int) {
        fun applied(index: Int) { this.index = index }
        fun observe(index: Int): Boolean {
            val changed = this.index != index
            this.index = index
            return changed
        }
    }

    companion object {
        private const val TAG = "Shairport"

        /** AirPlay volume is -144 (mute) or -30..0 dB, linear on the sender's slider. */
        fun toIndex(airplayVolume: Double, max: Int): Int =
            if (airplayVolume <= -30.0) 0
            else ((airplayVolume + 30.0) / 30.0 * max).roundToInt().coerceIn(0, max)

        /** [toIndex]'s inverse, for the sender: index 0 mutes. */
        fun toAirplayVolume(index: Int, max: Int): Double =
            if (index <= 0) -144.0 else index * 30.0 / max - 30.0
    }
}
