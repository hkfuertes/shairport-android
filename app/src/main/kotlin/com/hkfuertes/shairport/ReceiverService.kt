package com.hkfuertes.shairport

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The receiver: a foreground service in the app process that runs Shairport Sync in the :engine
 * process (EngineService, bound while it runs), plus optional NQPTP/Wi-Fi protection through su.
 */
class ReceiverService : Service() {
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var volumeSync: VolumeSync
    private lateinit var nowPlaying: NowPlaying
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var engine: ServiceConnection? = null
    /** The engine's binder: the way to its remote control. */
    @Volatile private var engineControl: Messenger? = null
    private var engineConfig: String? = null
    /** Retry unavailable root on the next receiver start, or an explicit AirPlay 2 request. */
    private var rootUnavailable = false
    /** Optional root features; closing stdin restores Wi-Fi and stops NQPTP. */
    @Volatile private var rootHelper: Process? = null
    /** Worker tasks queued before onDestroy must not start an engine afterwards. */
    @Volatile private var destroyed = false

    private val engineMessages = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            EngineService.MSG_NOW_PLAYING -> {
                val data = message.data
                val track = data.takeIf { it.getInt(NowPlaying.KEY_STATE) >= PlaybackState.STATE_PAUSED }
                EngineStatus.track(
                    track?.getString(MediaMetadata.METADATA_KEY_TITLE),
                    track?.getString(MediaMetadata.METADATA_KEY_ARTIST),
                    track?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                )
                nowPlaying.update(data)
            }
            EngineService.MSG_ADVERTISED -> EngineStatus.advertised(message.arg1 != 0, message.arg2 != 0)
        }
        true
    })

    /** The audio tap: its lead and 44.1 kHz restart the engine (config); its socket and silence go live. */
    private val tapListener: () -> Unit = {
        onWorker {
            startEngine()
            sendTap()
        }
    }

    /** NsdManager follows address changes by itself; the status shows the current address. */
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val ipv4 = properties.linkAddresses.firstOrNull { it.address is Inet4Address }
                ?.address?.hostAddress ?: return
            if (ipv4 == EngineStatus.address) return
            if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Wi-Fi address changed network=$network")
            // After a reconnect the POCO filters multicast again although the lock is held;
            // re-acquiring it re-applies it (otherwise mDNS queries never arrive).
            multicastLock?.run {
                release()
                acquire()
            }
            EngineStatus.wifiAddress(ipv4)
        }

        override fun onLost(network: Network) {
            Log.w(TAG, "Wi-Fi network lost network=$network")
            EngineStatus.wifiAddress(null)
        }
    }

    /** Applies setting changes from any source (settings screen or adb's SettingsReceiver). */
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { preferences, key ->
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Setting changed key=$key")
        if (key == Prefs.RECEIVER_ENABLED && !preferences.getBoolean(Prefs.RECEIVER_ENABLED, true)) stopSelf()
        else if (key == Prefs.NOW_PLAYING) nowPlaying.enabled = preferences.getBoolean(Prefs.NOW_PLAYING, false)
        else onWorker { startEngine() } // no-op unless the resulting configuration changed
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Receiver service created")
        Prefs.get(this).registerOnSharedPreferenceChangeListener(preferenceListener)
        AudioTapService.addListener(tapListener)
        createNotificationChannel()
        acquireWifiLocks()
        volumeSync = VolumeSync(this) { index, max ->
            runCatching { engineControl?.send(Message.obtain(null, EngineService.MSG_LOCAL_VOLUME, index, max)) }
                .onFailure { Log.w(TAG, "Could not forward local volume", it) }
        }.also { it.start() }
        nowPlaying = NowPlaying(this, ::remote)
        nowPlaying.enabled = Prefs.get(this).getBoolean(Prefs.NOW_PLAYING, false)
        EngineStatus.wifiAddress(wifiAddress())
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            wifiCallback,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { // the notification's "Stop"
            Prefs.get(this).edit().putBoolean(Prefs.RECEIVER_ENABLED, false).commit()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == NowPlaying.ACTION_REMOTE) { // the now playing notification's buttons
            remote(intent.getIntExtra(NowPlaying.EXTRA_COMMAND, -1))
            return START_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.notification_starting)))
        onWorker { startEngine() }
        return START_STICKY
    }

    override fun onDestroy() {
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Receiver service destroyed")
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(wifiCallback) }
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(preferenceListener)
        AudioTapService.removeListener(tapListener)
        // Unbind now (a destroyed service can't later); the waiting goes to the worker.
        destroyed = true
        engine?.let { runCatching { unbindService(it) } }
        engine = null
        val watcher = rootHelper
        onWorker {
            EngineStatus.engineStopped()
            awaitEngineExit()
            stopRoot(watcher)
        }
        volumeSync.stop()
        nowPlaying.release()
        multicastLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** A [NowPlaying] command for the engine's remote control (Engine.remote checks it). */
    private fun remote(command: Int) {
        runCatching { engineControl?.send(Message.obtain(null, EngineService.MSG_REMOTE_COMMAND, command, 0)) }
    }

    /** The audio tap's socket (or none) and silence, to the running engine: a copy of the socket. */
    private fun sendTap() {
        val tap = AudioTapService.tap
        val data = Bundle().apply {
            putParcelable(AudioTapService.KEY_SOCKET, tap?.socket)
            putBoolean(AudioTapService.KEY_SILENT, tap?.silent == true)
        }
        // A socket closed meanwhile (a newer tap) fails here; that newer tap follows.
        runCatching { engineControl?.send(Message.obtain(null, EngineService.MSG_TAP).apply { this.data = data }) }
            .onFailure { Log.w(TAG, "Audio tap not handed to the engine", it) }
    }

    /** (Re)starts the engine unless it is already running with the same configuration. */
    private fun startEngine() {
        if (destroyed) return
        val preferences = Prefs.get(this)
        val name = value(preferences, Prefs.SERVER_NAME)
        val airplay2 = preferences.getBoolean(Prefs.AIRPLAY_2, false)
        val config = config(preferences, name, airplay2)
        if (engine != null && config == engineConfig) {
            notifyForeground(getString(R.string.notification_active, name))
            return
        }
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Starting/reconfiguring engine airplay2=$airplay2 linkedVolume=${Prefs.linkedVolume(preferences)}")
        stopEngine()
        awaitEngineExit() // also one left by a previous instance of this service
        val configFile = File(filesDir, CONFIG_FILE)
        val shm = getExternalFilesDir(null)?.let { File(it, SHM_DIRECTORY) }
        shm?.let(::awaitDataBindMount)
        try {
            shm?.mkdirs()
            if (airplay2 || !rootUnavailable) {
                if (shm?.isDirectory == true) startRoot(airplay2, shm)
                else Prefs.disableRootFeatures(preferences)
            }
            // Root refusal (or a setting changed during its prompt): restart in the actual mode.
            if (destroyed || airplay2 != preferences.getBoolean(Prefs.AIRPLAY_2, false)) {
                stopRoot(rootHelper)
                onWorker { startEngine() }
                return
            }
            configFile.writeText(config)
        } catch (error: Exception) {
            stopRoot(rootHelper)
            Log.e(TAG, "Could not write Shairport configuration", error)
            notifyForeground(getString(R.string.notification_config_error))
            return
        }

        val startedAt = SystemClock.elapsedRealtime()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Engine service connected")
                engineControl = Messenger(service)
                EngineStatus.shairportRunning(true)
                sendTap()
            }
            override fun onServiceDisconnected(name: ComponentName) = onWorker { engineDied(this, startedAt) }
        }
        val intent = Intent(this, EngineService::class.java)
            .putExtra(EngineService.EXTRA_ARGUMENTS, arrayOf("shairport-sync", "-c", configFile.path))
            .putExtra(EngineService.EXTRA_SHM_DIRECTORY, shm?.path.orEmpty())
            .putExtra(EngineService.EXTRA_STATUS, engineMessages)
            // A change restarts the engine anyway: it changes ignore_volume_control.
            .putExtra(EngineService.EXTRA_LINKED_VOLUME, Prefs.linkedVolume(preferences))
        if (!bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            stopRoot(rootHelper)
            Log.e(TAG, "Could not start the engine process")
            notifyForeground(getString(R.string.notification_engine_error))
            return
        }
        engine = connection
        engineConfig = config
        notifyForeground(getString(R.string.notification_active, name))
    }

    /** The :engine process ended without being asked to (Shairport exited or crashed). */
    private fun engineDied(connection: ServiceConnection, startedAt: Long) {
        if (engine !== connection) return
        // ponytail: restart only engines that ran a while, so a broken setup can't spin.
        val restart = SystemClock.elapsedRealtime() - startedAt > MIN_UPTIME_FOR_RESTART_MS
        Log.w(TAG, "Shairport Sync exited" + if (restart) "; restarting" else "")
        stopEngine()
        if (restart) {
            Thread.sleep(RESTART_DELAY_MS)
            startEngine()
        } else {
            notifyForeground(getString(R.string.notification_engine_error))
        }
    }

    private fun stopEngine() {
        if (BuildConfig.DIAGNOSTIC_LOGS) Log.i(TAG, "Stopping engine bound=${engine != null}")
        engine?.let { runCatching { unbindService(it) } } // EngineService.onDestroy stops Shairport
        engine = null
        engineControl = null
        engineConfig = null
        EngineStatus.engineStopped()
        main.post { nowPlaying.update(Bundle.EMPTY) } // the engine says nothing more
        awaitEngineExit()
        stopRoot(rootHelper)
    }

    /** Shairport exits in well under a second; a new engine must not start inside the old process. */
    private fun awaitEngineExit() {
        val pid = enginePid() ?: return
        repeat(ENGINE_EXIT_POLLS) {
            Thread.sleep(ENGINE_EXIT_POLL_MS)
            if (enginePid() == null) return
        }
        Log.w(TAG, "Shairport Sync did not exit in time; killing its process")
        android.os.Process.killProcess(pid)
        repeat(ENGINE_EXIT_POLLS) {
            if (enginePid() == null) return
            Thread.sleep(ENGINE_EXIT_POLL_MS)
        }
    }

    /**
     * Android 11+ bind-mounts Android/data straight onto the lower filesystem a few seconds
     * after the FUSE /storage mount. An engine that maps NQPTP's shared memory before that
     * gets FUSE's page cache, which never sees NQPTP's writes: no clock, so no audio.
     */
    private fun awaitDataBindMount(shm: File) {
        val data = shm.parentFile?.parentFile?.parentFile?.path ?: return // files/<package>/data
        fun mounts() = runCatching { File("/proc/self/mountinfo").readLines() }.getOrDefault(emptyList())
        fun fuse() = mounts().any { it.split(' ').getOrNull(4) == "/storage/emulated" && " - fuse " in it }
        fun bound() = mounts().any { it.split(' ').getOrNull(4) == data }
        if (!fuse()) return // sdcardfs or a direct mount: already coherent
        repeat(DATA_MOUNT_POLLS) {
            if (bound()) return
            Thread.sleep(DATA_MOUNT_POLL_MS)
        }
        Log.w(TAG, "$data is still on FUSE; AirPlay 2 may get no clock")
    }

    private fun enginePid(): Int? = getSystemService(ActivityManager::class.java).runningAppProcesses
        ?.firstOrNull { it.processName == "$packageName:engine" }?.pid

    /** With root, protect Wi-Fi automatically; classic AirPlay still works without it. */
    private fun startRoot(airplay2: Boolean, shm: File) {
        val userId = android.os.Process.myUid() / PER_USER_RANGE
        val script = rootScript(
            "${applicationInfo.nativeLibraryDir}/libnqptp.so",
            "/data/media/$userId/Android/data/$packageName/files/${shm.name}",
            airplay2,
        )
        val process = try {
            ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        } catch (error: IOException) {
            rootUnavailable = true
            if (airplay2) Log.w(TAG, "No su; starting classic AirPlay", error)
            Prefs.disableRootFeatures(Prefs.get(this))
            return
        }
        rootHelper = process
        val ready = CountDownLatch(1)
        var rootReady = false
        Thread({
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (rootHelper !== process) return@forEachLine // an old watcher's cleanup
                    when (line) {
                        "$NQPTP_MARKER up" -> EngineStatus.nqptpRunning(true)
                        "$NQPTP_MARKER down" -> EngineStatus.nqptpRunning(false)
                        "$WIFI_MARKER up" -> Log.i(TAG, "Root Wi-Fi protection enabled")
                        "$WIFI_MARKER down" -> Log.i(TAG, "Root Wi-Fi protection unavailable on this device")
                        ROOT_READY -> { rootReady = true; ready.countDown() }
                        else -> Log.i(TAG, line)
                    }
                }
            }
            ready.countDown() // su refused or ended
            onWorker {
                if (rootHelper === process && !destroyed) {
                    Log.w(TAG, "Root helper exited; starting without root")
                    rootUnavailable = true
                    Prefs.disableRootFeatures(Prefs.get(this))
                    stopEngine()
                    startEngine()
                }
            }
        }, "root-log").start()
        if (!ready.await(ROOT_START_TIMEOUT_S, TimeUnit.SECONDS) || !rootReady) {
            rootUnavailable = true
            Prefs.disableRootFeatures(Prefs.get(this))
            stopRoot(process)
            return
        }
        rootUnavailable = false
        if (airplay2 && !EngineStatus.nqptp) Prefs.disableRootFeatures(Prefs.get(this))
    }

    private fun stopRoot(process: Process?) {
        process ?: return
        if (rootHelper === process) rootHelper = null
        runCatching { process.outputStream.close() } // EOF restores Wi-Fi and stops NQPTP
        if (!process.waitFor(ROOT_STOP_TIMEOUT_S, TimeUnit.SECONDS)) process.destroy()
        EngineStatus.nqptpRunning(false)
    }

    // No port override: use Shairport's defaults, 7000 for AirPlay 2 and 5000 for classic.
    private fun config(preferences: SharedPreferences, name: String, airplay2: Boolean): String {
        val tap = AudioTapService.tap
        return """
        general = {
          name = ${quote(name)};
          model = ${quote(if (airplay2) value(preferences, Prefs.MODEL) else Prefs.GENERIC_MODEL)};
          playback_mode = ${quote(value(preferences, Prefs.PLAYBACK_MODE))};
          output_backend = "aaudio";
          service_type = ${if (airplay2) "\"auto\"" else "\"classic\""}; // auto: classic without NQPTP
          airplay_device_id = ${Prefs.deviceId(this)}; // the app has no MAC address to use
          ignore_volume_control = ${quote(if (Prefs.linkedVolume(preferences)) "yes" else "no")}; // linked: VolumeSync maps it onto STREAM_MUSIC
          volume_range_db = 40; // when Shairport sets the volume: its default 96 dB leaves half the slider near silent
          // The audio tap gets the audio this far ahead (the AAudio buffer), as long as it asks.
          audio_backend_buffer_desired_length_in_seconds = ${tap?.lead ?: AudioTapService.MIN_LEAD};
          // The tap gets Shairport's rate; an app that can't use 48 kHz asks for 44.1 kHz only.
          airplay_2_44100_only_mode = ${quote(if (tap?.only44100 == true) "on" else "off")};
        };
        metadata = {
          enabled = "yes";
          include_cover_art = "yes"; // for NowPlaying, through the metadata hub (patch 0010)
          cover_art_cache_directory = ${quote(File(cacheDir, "coverart").path)};
          socket_address = "127.0.0.1";
          socket_port = ${volumeSync.port};
        };
        diagnostics = {
          statistics = "yes"; // ponytail: sync stats in logcat until AAudio is proven
        };
    """.trimIndent() + "\n"
    }

    private fun quote(value: String): String {
        val escaped = value.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ")
        return "\"$escaped\""
    }

    /** A text setting; blank (e.g. a cleared name) falls back to its default. */
    private fun value(preferences: SharedPreferences, key: String): String =
        preferences.getString(key, null).takeUnless { it.isNullOrBlank() }
            ?: Prefs.defaults(this)[key] as String

    @Suppress("DEPRECATION") // allNetworks: simplest way to read the current Wi-Fi address once
    private fun wifiAddress(): String? {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        return connectivity.allNetworks.firstNotNullOfOrNull { network ->
            if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) null
            else connectivity.getLinkProperties(network)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
        }
    }

    /**
     * Multicast for mDNS. The high-performance lock keeps the receiver reachable with the screen
     * off up to Android 13; from 14 on it only works with the screen on. With root, automatic
     * Wi-Fi protection forces low-latency mode independently of the AirPlay version.
     */
    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: the lock that still works before API 34
    private fun acquireWifiLocks() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wifi.createMulticastLock(TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun notifyForeground(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ReceiverService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_airplay_audio),
                    getString(R.string.notification_stop),
                    stop,
                ).build(),
            )
            .setSmallIcon(R.drawable.ic_airplay_audio) // alpha-only glyph, as status icons need
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openApp)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    companion object {
        private const val TAG = "Shairport"
        private const val ACTION_STOP = "com.hkfuertes.shairport.STOP"
        private const val CHANNEL_ID = "shairport_receiver"
        private const val NOTIFICATION_ID = 1
        private const val PER_USER_RANGE = 100000
        private const val CONFIG_FILE = "shairport-sync.conf"
        private const val SHM_DIRECTORY = "nqptp-shm"
        private const val MIN_UPTIME_FOR_RESTART_MS = 30_000L
        private const val RESTART_DELAY_MS = 2_000L
        private const val ENGINE_EXIT_POLLS = 50
        private const val ENGINE_EXIT_POLL_MS = 100L
        private const val DATA_MOUNT_POLLS = 60
        private const val DATA_MOUNT_POLL_MS = 500L
        /** Covers Magisk's grant prompt (10 s by default). */
        private const val ROOT_START_TIMEOUT_S = 15L
        private const val ROOT_STOP_TIMEOUT_S = 3L

        /** One worker for every instance: a new service's start waits for the old one's stop. */
        private val worker = Executors.newSingleThreadExecutor()

        private fun onWorker(task: () -> Unit) {
            worker.execute(task)
        }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ReceiverService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ReceiverService::class.java))
        }
    }
}
