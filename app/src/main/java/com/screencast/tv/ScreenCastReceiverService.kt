package com.screencast.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.common.PlaybackException
import android.os.Binder
import androidx.core.app.NotificationCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Minimal UPnP AV MediaRenderer:
 * - SSDP M-SEARCH discovery on UDP/1900
 * - HTTP device/service descriptions
 * - SOAP AVTransport actions (SetAVTransportURI, Play, Pause, Stop, queries)
 *
 * This is a first protocol implementation, not a certified DLNA stack.
 */
class ScreenCastReceiverService : Service() {
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var httpServer: ServerSocket? = null
    @Volatile private var ssdpSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    /** Adresses IPv4 de la TV au dernier contrôle : un changement relance la découverte DLNA. */
    @Volatile private var knownAddresses: Set<String> = emptySet()
    /** Réveille l'annonceur SSDP pour s'annoncer tout de suite (au lieu d'attendre 90 s). */
    private val announceNow = LinkedBlockingQueue<Unit>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkCheck = Runnable { checkNetworkChange() }
    @Volatile private var player: ExoPlayer? = null
    private val localBinder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var nativeEngines: AirPlayEngine
    private val _status = MutableStateFlow(ScreenCastStatus(serviceActive = true))
    val status: StateFlow<ScreenCastStatus> = _status

    inner class LocalBinder : Binder() { fun service(): ScreenCastReceiverService = this@ScreenCastReceiverService }
    fun player(): ExoPlayer? = player

    // ---- AirPlay ----
    private val mirrorRenderer = MirrorRenderer()
    private val mirrorAudio = MirrorAudio()
    private val airPlaySessions = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var mirrorSessionId: String? = null
    /** Session AirPlay qui a envoyé la vidéo en cours (mode « vidéo AirPlay », pas recopie). */
    @Volatile private var airPlayVideoSessionId: String? = null
    /** Reprises automatiques après une erreur réseau pour la vidéo en cours. */
    private var recoveryAttempts = 0

    /** Surface plein écran fournie par l'interface (null quand elle disparaît). */
    fun setMirrorSurface(surface: android.view.Surface?) = mirrorRenderer.setSurface(surface)

    /** Arrête la lecture en cours (DLNA ou vidéo AirPlay), par exemple via la touche Retour. */
    fun stopMedia() = stopPlayback()

    /**
     * Touches média pendant une vidéo : Lecture-Pause, avance/retour rapide (±10 s). Les flèches et OK sont gérés par l'écran (choix du bouton).
     * Retourne true si la touche a été utilisée. À appeler sur le thread principal.
     */
    fun handleRemoteKey(keyCode: Int): Boolean {
        val p = player ?: return false
        if (p.mediaItemCount == 0) return false
        when (keyCode) {
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_SPACE ->
                if (p.isPlaying) p.pause() else { if (p.playbackState == Player.STATE_ENDED) p.seekTo(0); p.play() }
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> p.play()
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> p.pause()
            android.view.KeyEvent.KEYCODE_MEDIA_STOP -> stopPlayback()
            android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> p.seekTo(p.currentPosition + 10_000)
            android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> p.seekTo((p.currentPosition - 10_000).coerceAtLeast(0))
            else -> return false
        }
        return true
    }

    private fun bringToFront() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }.onFailure { Diag.w(TAG, "Unable to bring ScreenCast to front", it) }
    }

    private val airPlayEvents = object : AirPlayEvents {
        override fun onSessionConnected(sessionId: String, source: String) {
            airPlaySessions[sessionId] = source
            _status.update { it.copy(airPlayClient = source.ifBlank { getString(R.string.apple_device) }) }
        }

        override fun onSessionDisconnected(sessionId: String) {
            airPlaySessions.remove(sessionId)
            if (mirrorSessionId == sessionId) endMirror()
            if (airPlayVideoSessionId == sessionId) { airPlayVideoSessionId = null; stopPlayback() }
            _status.update { it.copy(airPlayClient = airPlaySessions.values.firstOrNull(), pinCode = null) }
        }

        override fun onPinRequested(sessionId: String, code: String) {
            _status.update { it.copy(pinCode = code.ifBlank { null }) }
            mainHandler.post { bringToFront() }
        }

        override fun onMirrorVideoSetup(sessionId: String) {
            mirrorSessionId = sessionId
            _status.update { it.copy(pinCode = null) }
        }

        override fun onVideoConfig(sessionId: String, width: Int, height: Int, hevc: Boolean) {
            mirrorSessionId = sessionId
            mirrorRenderer.configure(width, height, hevc)
            val wasActive = _status.value.mirrorActive
            _status.update {
                it.copy(mirrorActive = true, pinCode = null,
                    mirrorWidth = if (width > 0) width else it.mirrorWidth,
                    mirrorHeight = if (height > 0) height else it.mirrorHeight,
                    mirroring = "Recopie en cours")
            }
            if (!wasActive) mainHandler.post { bringToFront() }
        }

        override fun onVideoData(sessionId: String, data: ByteArray, pts: Long) {
            if (!_status.value.mirrorActive) {
                mirrorSessionId = sessionId
                _status.update { it.copy(mirrorActive = true, mirroring = "Recopie en cours") }
                mainHandler.post { bringToFront() }
            }
            mirrorRenderer.onFrame(data)
        }

        override fun onVideoTeardown(sessionId: String) { if (mirrorSessionId == sessionId) endMirror() }

        override fun onAudioSetup(sessionId: String, mirror: Boolean) = mirrorAudio.start()
        override fun onAudioFormat(sessionId: String, codec: Int) = mirrorAudio.setCodec(codec)
        override fun onAudioData(sessionId: String, data: ByteArray, pts: Long) = mirrorAudio.onPacket(data)
        override fun onAudioTeardown(sessionId: String) = mirrorAudio.stop()

        override fun onUrlPlay(sessionId: String, url: String, startPosition: Double, clientName: String) {
            if (url.isBlank()) return
            Diag.i(TAG, "AirPlay video: $url (start=$startPosition, from $clientName)")
            airPlayVideoSessionId = sessionId
            currentUri = url
            currentMetadata = ""
            // Le « client » est parfois un identifiant technique (ex. com.apple.WebKit.GPU pour Safari) : préférer le nom de l'appareil.
            val technical = { n: String -> n.isBlank() || (n.contains('.') && !n.contains(' ')) }
            val device = airPlaySessions[sessionId]?.takeUnless(technical) ?: clientName.takeUnless(technical)
            _status.update { it.copy(mediaTitle = device?.let { d -> getString(R.string.video_from, d) } ?: getString(R.string.video_from_iphone)) }
            startPlayback()
            mainHandler.post { reportAirPlayState() }
            // AirPlay donne la position de départ soit en secondes, soit en fraction de la durée (0..1).
            pendingStartFraction = if (startPosition > 0.0 && startPosition < 1.0) startPosition else 0.0
            if (startPosition >= 1.0) mainHandler.post { player?.seekTo((startPosition * 1000).toLong()) }
            mainHandler.post { bringToFront() }
        }

        override fun onUrlSeek(sessionId: String, seconds: Double) {
            if (sessionId != airPlayVideoSessionId) return // commande d'un autre appareil : ne pas toucher à la vidéo en cours
            mainHandler.post { player?.seekTo((seconds * 1000).toLong().coerceAtLeast(0L)) }
        }

        override fun onUrlPlaying(sessionId: String, playing: Boolean) {
            if (sessionId != airPlayVideoSessionId) { Diag.i(TAG, "AirPlay rate ignoré (session $sessionId non active)"); return }
            if (playing) mainHandler.post { player?.play() } else pausePlayback()
        }

        override fun onUrlStop(sessionId: String) {
            if (airPlayVideoSessionId != sessionId) return
            airPlayVideoSessionId = null
            stopPlayback()
        }
    }

    /** Envoie l'état de lecture à l'iPhone pour une vidéo AirPlay (à appeler sur le thread principal). */
    private fun reportAirPlayState() {
        val sid = airPlayVideoSessionId ?: return
        val p = player ?: return
        val state = when {
            p.playerError != null -> "error"
            p.playbackState == Player.STATE_ENDED || (p.playbackState == Player.STATE_IDLE && p.mediaItemCount == 0) -> "ended"
            p.isPlaying -> "playing"
            p.playbackState == Player.STATE_BUFFERING || (p.playbackState == Player.STATE_IDLE && p.mediaItemCount > 0) -> "loading"
            else -> "paused"
        }
        val rate = if (p.isPlaying) 1.0 else 0.0
        val position = p.currentPosition.coerceAtLeast(0L) / 1000.0
        val duration = p.duration.takeIf { it > 0L }?.div(1000.0) ?: 0.0
        pool.execute { nativeEngines.reportAirPlayVideoState(sid, rate, state, position, duration) }
    }

    private fun endMirror() {
        mirrorSessionId = null
        mirrorRenderer.stop()
        mirrorAudio.stop()
        _status.update { it.copy(mirrorActive = false, mirroring = "Prêt") }
    }

    private fun attachPlayer(value: ExoPlayer) {
        player = value
        value.volume = if (muted) 0f else volumePercent / 100f
        value.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                cachedPositionMs = value.currentPosition.coerceAtLeast(0L)
                cachedDurationMs = value.duration.takeIf { it > 0L } ?: 0L
                transportState = when (playbackState) {
                    Player.STATE_READY -> if (value.isPlaying) "PLAYING" else "PAUSED_PLAYBACK"
                    Player.STATE_ENDED, Player.STATE_IDLE -> "STOPPED"
                    Player.STATE_BUFFERING -> "TRANSITIONING"
                    else -> transportState
                }
                _status.update { it.copy(hasMedia = value.mediaItemCount > 0, isPlaying = value.isPlaying) }
                if (playbackState == Player.STATE_READY) {
                    val fraction = pendingStartFraction
                    if (fraction > 0.0 && value.duration > 0L) {
                        pendingStartFraction = 0.0
                        value.seekTo((value.duration * fraction).toLong())
                    }
                    notifyAvTransport() // durée désormais connue
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && recoveryAttempts > 0) { Diag.i(TAG, "Playback recovered after $recoveryAttempts retry(ies)"); recoveryAttempts = 0 }
                cachedPositionMs = value.currentPosition.coerceAtLeast(0L)
                cachedDurationMs = value.duration.takeIf { it > 0L } ?: 0L
                transportState = if (isPlaying) "PLAYING" else if (value.playbackState == Player.STATE_READY) "PAUSED_PLAYBACK" else transportState
                _status.update { it.copy(hasMedia = value.mediaItemCount > 0, isPlaying = isPlaying) }
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                _status.update { it.copy(hasMedia = mediaItem != null) }
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // Coupure réseau prolongée : reprendre à la même position plutôt que d'abandonner.
                if (error.errorCode in RECOVERABLE_ERRORS && recoveryAttempts < MAX_RECOVERY_ATTEMPTS && value.mediaItemCount > 0) {
                    recoveryAttempts++
                    val waitMs = 3000L * recoveryAttempts
                    Diag.w(TAG, "Network error (${error.errorCodeName}), retry $recoveryAttempts/$MAX_RECOVERY_ATTEMPTS in ${waitMs} ms at ${value.currentPosition} ms")
                    transportState = "TRANSITIONING"
                    mainHandler.postDelayed({
                        val p = player ?: return@postDelayed
                        if (p.mediaItemCount == 0) return@postDelayed // arrêtée entre-temps
                        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) p.seekToDefaultPosition()
                        p.prepare()
                    }, waitMs)
                    return
                }
                // Vidéo illisible : prévenir l'émetteur, quitter le plein écran noir, afficher un message.
                Diag.e(TAG, "Playback error (${error.errorCodeName})", error)
                lastPlaybackError = true
                reportAirPlayState()
                _status.update { it.copy(playbackError = getString(R.string.playback_error, error.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' '))) }
                mainHandler.postDelayed({ stopPlayback() }, 300)
            }
        })
    }
    override fun onBind(intent: Intent?): IBinder = localBinder
    @Volatile private var currentUri: String = ""
    @Volatile private var currentMetadata: String = ""
    /** État de transport UPnP ; chaque changement est notifié aux abonnés (Windows, BubbleUPnP…). */
    @Volatile private var transportState: String = "STOPPED"
        set(value) {
            val changed = field != value
            field = value
            if (changed) notifyAvTransport()
        }
    @Volatile private var cachedPositionMs: Long = 0L
    /** Dernière lecture en échec : signalé dans GetTransportInfo (TransportStatus). */
    @Volatile private var lastPlaybackError = false

    // « Un problème ? » : le rapport n'est servi qu'avec ce jeton, pendant 15 min après l'ouverture sur la TV.
    @Volatile private var diagnosticToken: String? = null
    @Volatile private var diagnosticExpiresAt = 0L
    @Volatile private var diagnosticCode = ""

    /** Prépare le rapport pour un téléphone : adresse à mettre dans le QR code et code court. */
    fun openDiagnostic(): DiagnosticAccess {
        val random = java.security.SecureRandom()
        val token = (1..24).map { "abcdefghijkmnpqrstuvwxyz23456789"[random.nextInt(32)] }.joinToString("")
        diagnosticCode = (1..6).map { "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"[random.nextInt(32)] }.joinToString("")
        diagnosticToken = token
        diagnosticExpiresAt = System.currentTimeMillis() + 15 * 60_000L
        _status.update { it.copy(diagnosticViewed = false) }
        Diag.i(TAG, "Diagnostic report opened (code $diagnosticCode)")
        val port = httpServer?.localPort ?: HTTP_PORT
        return DiagnosticAccess("http://${localIp()}:$port/diagnostic?k=$token", diagnosticCode, DiagnosticReport.summary(this, _status.value))
    }

    fun closeDiagnostic() { diagnosticToken = null }

    private fun serveDiagnostic(client: Socket, query: String) {
        val token = diagnosticToken
        val given = query.split('&').firstOrNull { it.startsWith("k=") }?.removePrefix("k=")
        if (token == null || given != token || System.currentTimeMillis() > diagnosticExpiresAt) {
            respond(client, 403, "text/html; charset=utf-8",
                "<meta name=viewport content='width=device-width'><p style='font-family:sans-serif'>${getString(R.string.web_expired)}</p>")
            return
        }
        val extra = mapOf(
            "Transport DLNA" to transportState,
            "Reprises réseau (vidéo en cours)" to recoveryAttempts.toString(),
            "Abonnés aux événements" to gena.count().toString()
        )
        val report = DiagnosticReport.build(this, _status.value, diagnosticCode, extra)
        respond(client, 200, "text/html; charset=utf-8", DiagnosticReport.html(this, report, diagnosticCode), mapOf("Cache-Control" to "no-store"))
        _status.update { it.copy(diagnosticViewed = true) }
    }
    /** Position de départ AirPlay donnée en fraction de la durée (0..1), appliquée quand la durée est connue. */
    @Volatile private var pendingStartFraction = 0.0
    @Volatile private var cachedDurationMs: Long = 0L
    // Les contrôleurs UPnP attendent un vrai UUID (8-4-4-4-12) après "uuid:", sinon ils ignorent l'appareil.
    private val uuid: String by lazy {
        val androidId = android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "android-tv"
        "uuid:" + java.util.UUID.nameUUIDFromBytes("ScreenCast-DLNA##$androidId".toByteArray(Charsets.UTF_8))
    }
    private val deviceType = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private val avTransportType = "urn:schemas-upnp-org:service:AVTransport:1"
    private val connectionManagerType = "urn:schemas-upnp-org:service:ConnectionManager:1"
    private val renderingControlType = "urn:schemas-upnp-org:service:RenderingControl:1"
    private val ssdpTargets by lazy { listOf("upnp:rootdevice", deviceType, avTransportType, renderingControlType, connectionManagerType, uuid) }
    private val gena by lazy { GenaEvents(pool) }

    /** Volume DLNA (0–100) et sourdine, appliqués au lecteur (indépendants du volume de la TV). */
    @Volatile private var volumePercent = 100
    @Volatile private var muted = false

    /**
     * Formats que le lecteur sait lire. Windows « Caster sur l'appareil » convertit lui-même
     * les autres formats (WMV, AVI…) vers l'un de ceux-ci.
     */
    private val sinkProtocolInfo = listOf(
        "video/mp4", "video/x-m4v", "video/quicktime", "video/x-matroska", "video/x-mkv", "video/webm",
        "video/mp2t", "video/vnd.dlna.mpeg-tts", "video/mpeg", "video/3gpp",
        "audio/mpeg", "audio/mp3", "audio/mp4", "audio/x-m4a", "audio/aac", "audio/x-aac",
        "audio/flac", "audio/x-flac", "audio/wav", "audio/x-wav", "audio/ogg", "audio/webm",
        "application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml"
    ).joinToString(",") { "http-get:*:$it:*" }

    /** Icône affichée par Windows et les applis DLNA (générée à partir du logo de l'appli). */
    private val iconPng: ByteArray by lazy {
        val size = 120
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(0xFF080D18.toInt())
        androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_screencast_foreground)?.let {
            it.setBounds(0, 0, size, size); it.draw(canvas)
        }
        java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    override fun onCreate() {
        super.onCreate()
        Diag.install(this)
        Diag.i(TAG, "Service started")
        // Rotation du téléphone : l'écran de la TV suit le format réel de l'image reçue.
        mirrorRenderer.onOutputSize = { w, h ->
            _status.update { if (it.mirrorWidth == w && it.mirrorHeight == h) it else it.copy(mirrorWidth = w, mirrorHeight = h) }
        }
        // Type « appareil connecté » : autorisé au démarrage de la TV (Android 15 interdit mediaPlayback depuis BOOT_COMPLETED).
        startForegroundTyped(includeMediaPlayback = false)
        player = buildPlayer()
        attachPlayer(player!!)
        nativeEngines = UxPlayEngine(applicationContext, deviceName = "TV", events = airPlayEvents)
        serviceScope.launch {
            nativeEngines.status.collect { native ->
                _status.update {
                    it.copy(airPlay = native.airPlay,
                        mirroring = if (it.mirrorActive) it.mirroring else native.mirroring, detail = native.detail)
                }
            }
        }
        serviceScope.launch { nativeEngines.startReceivers() }
        _status.update { it.copy(serviceActive = true, dlna = "Démarrage…") }
        running.set(true)
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("ScreenCast-DLNA").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) { Diag.w(TAG, "Multicast lock unavailable", e) }
        pool.execute { runHttpServer() }
        pool.execute { runSsdpServer() }
        pool.execute { sendAliveAnnouncements() }
        knownAddresses = currentAddresses()
        watchNetwork()
        mainHandler.post(positionPoller)
    }

    /** Rafraîchit la position/durée toutes les secondes pour GetPositionInfo (thread principal requis par ExoPlayer). */
    private val positionPoller = object : Runnable {
        override fun run() {
            player?.let { p ->
                if (p.mediaItemCount > 0) {
                    cachedPositionMs = p.currentPosition.coerceAtLeast(0L)
                    cachedDurationMs = p.duration.takeIf { it > 0L } ?: cachedDurationMs
                } else {
                    cachedPositionMs = 0L
                    cachedDurationMs = 0L
                }
            }
            reportAirPlayState()
            if (running.get()) mainHandler.postDelayed(this, 1000L)
        }
    }

    /**
     * Lecteur réglé pour le réseau local (AirPlay / DLNA) :
     * - démarrage après 0,5 s de tampon au lieu de 2,5 s, reprise après 1 s au lieu de 5 s ;
     * - estimation de débit initiale élevée (25 Mb/s) : un flux HLS démarre directement en haute
     *   qualité au lieu de commencer flou puis de monter en qualité.
     */
    @OptIn(UnstableApi::class)
    private fun buildPlayer(): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 1_000
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val bandwidthMeter = DefaultBandwidthMeter.Builder(applicationContext)
            .setInitialBitrateEstimate(25_000_000L)
            .build()
        // En-têtes DLNA : certains serveurs (dont le partage multimédia de Windows) les attendent.
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setDefaultRequestProperties(mapOf("transferMode.dlna.org" to "Streaming", "getcontentFeatures.dlna.org" to "1"))
        // Micro-coupures réseau : jusqu'à 8 nouvelles tentatives par segment (1 s, 2 s… 5 s max entre deux),
        // au lieu de 3 par défaut. Les vraies erreurs (404, 403…) échouent toujours immédiatement.
        val retryPolicy = object : DefaultLoadErrorHandlingPolicy(8) {
            override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                // Refus du serveur (4xx sauf 408/429) : inutile d'insister, l'erreur s'affiche tout de suite.
                val http = info.exception as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
                if (http != null && http.responseCode in 400..499 && http.responseCode != 408 && http.responseCode != 429) {
                    return androidx.media3.common.C.TIME_UNSET
                }
                val base = super.getRetryDelayMsFor(info)
                return if (base == androidx.media3.common.C.TIME_UNSET) base else minOf(info.errorCount * 1000L, 5000L)
            }
        }
        val mediaSourceFactory = DefaultMediaSourceFactory(DefaultDataSource.Factory(applicationContext, httpFactory))
            .setLoadErrorHandlingPolicy(retryPolicy)
        return ExoPlayer.Builder(applicationContext)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Lancé depuis l'appli (premier plan) : on ajoute le type lecture média.
        if (intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) != true) {
            runCatching { startForegroundTyped(includeMediaPlayback = true) }
                .onFailure { Diag.w(TAG, "mediaPlayback foreground type refused", it) }
        }
        return START_STICKY
    }

    private fun startForegroundTyped(includeMediaPlayback: Boolean) {
        var type = 0
        if (Build.VERSION.SDK_INT >= 29) {
            type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (includeMediaPlayback) type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }
        androidx.core.app.ServiceCompat.startForeground(this, 41, buildNotification(), type)
    }

    override fun onDestroy() {
        running.set(false)
        _status.update { it.copy(serviceActive = false, dlna = "Arrêté") }
        sendByeAnnouncements()
        gena.clear()
        try { ssdpSocket?.close() } catch (_: Exception) {}
        try { httpServer?.close() } catch (_: Exception) {}
        try { multicastLock?.release() } catch (_: Exception) {}
        networkCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        announceNow.offer(Unit) // libère l'annonceur
        serviceScope.cancel()
        if (::nativeEngines.isInitialized) nativeEngines.stopReceivers()
        mirrorRenderer.release()
        mirrorAudio.release()
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        pool.shutdownNow()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val channel = "screencast_receiver"
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(channel, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val openIntent = Intent(this, MainActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(openPendingIntent)
            .setOngoing(true).build()
    }

    /**
     * Serveur HTTP DLNA. S'il s'arrête sur une erreur (réseau coupé, port pris…), il redémarre
     * tout seul après quelques secondes au lieu de rester éteint jusqu'au redémarrage de l'appli.
     */
    private fun runHttpServer() {
        var failures = 0
        while (running.get()) {
            try {
                // Port fixe : après un redémarrage, Windows et les applis DLNA retrouvent la TV à la même adresse.
                val server = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(HTTP_PORT)) } }
                    .getOrElse { Diag.w(TAG, "Port $HTTP_PORT busy, using a random port", it); ServerSocket(0) }
                httpServer = server
                val port = server.localPort
                Diag.i(TAG, "DLNA HTTP server listening on $port")
                // Ne pas écraser « Disponible sur le réseau » si la découverte SSDP a démarré avant.
                _status.update { if (it.dlna.startsWith("Disponible")) it else it.copy(dlna = "Serveur HTTP actif") }
                if (failures > 0) announceNow.offer(Unit) // le port a pu changer : se réannoncer
                failures = 0
                while (running.get()) {
                    val socket = server.accept()
                    pool.execute { handleHttp(socket, port) }
                }
            } catch (e: Exception) {
                if (!running.get()) return
                failures++
                _status.update { it.copy(dlna = "Erreur du serveur HTTP") }
                Diag.e(TAG, "HTTP server stopped, restarting (attempt $failures)", e)
                runCatching { httpServer?.close() }
                if (!sleepQuietly(minOf(failures, 10) * 1000L)) return
            }
        }
    }

    private fun handleHttp(socket: Socket, port: Int) {
        socket.use { client ->
            try {
                client.soTimeout = 8000
                val input = BufferedInputStream(client.getInputStream())
                val requestLine = readLine(input) ?: return
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val parts = requestLine.split(" ")
                if (parts.size < 2) { respond(client, 400, "text/plain", "Bad Request"); return }
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore("?")
                val query = parts[1].substringAfter("?", "")
                val body = if (method == "POST") {
                    if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) readChunked(input)
                    else {
                        val length = headers["content-length"]?.toIntOrNull() ?: 0
                        ByteArray(length.coerceIn(0, MAX_BODY)).also { readFully(input, it) }.toString(Charsets.UTF_8)
                    }
                } else ""
                if (method == "HEAD") { respondHead(client, path, port); return }
                when {
                    method == "GET" && path == "/device.xml" ->
                        respond(client, 200, "text/xml; charset=utf-8", deviceDescription(port, client.localAddress?.hostAddress?.takeIf { client.localAddress is Inet4Address } ?: localIp()))
                    method == "GET" && path == "/avtransport.xml" ->
                        respond(client, 200, "text/xml; charset=utf-8", avTransportScpd())
                    method == "GET" && path == "/connectionmanager.xml" ->
                        respond(client, 200, "text/xml; charset=utf-8", connectionManagerScpd())
                    method == "GET" && path == "/renderingcontrol.xml" ->
                        respond(client, 200, "text/xml; charset=utf-8", renderingControlScpd())
                    method == "GET" && path == "/icon.png" ->
                        respond(client, 200, "image/png", iconPng)
                    method == "GET" && path == "/diagnostic" ->
                        serveDiagnostic(client, query)
                    method == "POST" && path == "/upnp/control/renderingcontrol" ->
                        handleRenderingSoap(client, headers, body)
                    (method == "SUBSCRIBE" || method == "UNSUBSCRIBE") && path.startsWith("/upnp/event/") ->
                        handleEventRequest(client, method, path.removePrefix("/upnp/event/"), headers)
                    method == "POST" && path == "/upnp/control/avtransport" ->
                        handleSoap(client, headers, body)
                    method == "POST" && path == "/upnp/control/connectionmanager" ->
                        handleConnectionSoap(client, headers, body)
                    else -> respond(client, 404, "text/plain", "Not found")
                }
            } catch (e: Exception) { Diag.w(TAG, "HTTP request error", e) }
        }
    }

    /** L'en-tête SOAPACTION vise-t-il un autre service que celui de cette URL de contrôle ? */
    private fun wrongService(headers: Map<String, String>, expected: String): Boolean {
        val svc = headers["soapaction"]?.trim()?.trim('"')?.substringBefore('#', "") ?: return false
        return svc.isNotEmpty() && !svc.contains(expected, ignoreCase = true)
    }

    private fun handleSoap(client: Socket, headers: Map<String, String>, body: String) {
        if (wrongService(headers, "AVTransport")) { soapFault(client, 401, "Invalid Action"); return }
        val action = headers["soapaction"]?.substringAfter('#')?.trim('"')
            ?: soapActionFromBody(body)
            ?: "Unknown"
        val instance = xmlValue(body, "InstanceID") ?: "0"
        val result: String? = when (action) {
            "SetAVTransportURI" -> {
                currentUri = xmlValue(body, "CurrentURI") ?: ""
                currentMetadata = xmlValue(body, "CurrentURIMetaData") ?: ""
                val title = mediaTitleFor(currentUri, currentMetadata)
                _status.update { it.copy(mediaTitle = title) }
                Diag.i(TAG, "SetAVTransportURI from ${client.inetAddress.hostAddress}: $currentUri")
                airPlayVideoSessionId = null // une lecture DLNA ne doit pas être signalée à un iPhone
                pendingStartFraction = 0.0
                stopPlayback()
                notifyAvTransport()
                ""
            }
            "Play" -> { startPlayback(); "" }
            "Pause" -> { pausePlayback(); "" }
            "Stop" -> { stopPlayback(); "" }
            "Seek" -> {
                val unit = xmlValue(body, "Unit")?.trim()?.uppercase() ?: "REL_TIME"
                if (unit != "REL_TIME" && unit != "ABS_TIME") { soapFault(client, 710, "Seek mode not supported"); return }
                val targetMs = parseUpnpTimeMs(xmlValue(body, "Target") ?: "")
                val durMs = cachedDurationMs
                if (targetMs == null || (durMs > 0 && targetMs > durMs)) { soapFault(client, 711, "Illegal seek target"); return }
                seekPlayback(targetMs)
                ""
            }
            "GetTransportInfo" -> "<CurrentTransportState>$transportState</CurrentTransportState><CurrentTransportStatus>${if (lastPlaybackError) "ERROR_OCCURRED" else "OK"}</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>"
            "GetPositionInfo" -> {
                val pos = cachedPositionMs.coerceAtLeast(0L).div(1000)
                val dur = cachedDurationMs.coerceAtLeast(0L).div(1000)
                "<Track>1</Track><TrackDuration>${time(dur)}</TrackDuration><TrackMetaData>${xmlEscape(currentMetadata)}</TrackMetaData><TrackURI>${xmlEscape(currentUri)}</TrackURI><RelTime>${time(pos.toLong())}</RelTime><AbsTime>${time(pos.toLong())}</AbsTime><RelCount>0</RelCount><AbsCount>0</AbsCount>"
            }
            "GetMediaInfo" -> "<NrTracks>1</NrTracks><MediaDuration>${time(cachedDurationMs.coerceAtLeast(0L) / 1000)}</MediaDuration><CurrentURI>${xmlEscape(currentUri)}</CurrentURI><CurrentURIMetaData>${xmlEscape(currentMetadata)}</CurrentURIMetaData><NextURI></NextURI><NextURIMetaData></NextURIMetaData><PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium><WriteStatus>NOT_WRITABLE</WriteStatus>"
            "GetDeviceCapabilities" -> "<PlayMedia>NETWORK</PlayMedia><RecMedia>NOT_IMPLEMENTED</RecMedia><RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>"
            "GetTransportSettings" -> "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>"
            "GetCurrentTransportActions" -> "<Actions>${currentTransportActions()}</Actions>"
            "SetPlayMode", "SetNextAVTransportURI" -> ""
            else -> null
        }
        if (result == null) { soapFault(client, 401, "Invalid Action"); return }
        val xml = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:${action}Response xmlns:u="$avTransportType">$result</u:${action}Response></s:Body></s:Envelope>"""
        respond(client, 200, "text/xml; charset=utf-8", xml, mapOf("EXT" to "", "Server" to "ScreenCast/1.0 UPnP/1.1"))
    }

    private fun handleConnectionSoap(client: Socket, headers: Map<String, String>, body: String) {
        if (wrongService(headers, "ConnectionManager")) { soapFault(client, 401, "Invalid Action"); return }
        val action = headers["soapaction"]?.substringAfter('#')?.trim('"')
            ?: soapActionFromBody(body) ?: "Unknown"
        val result: String? = when (action) {
            "GetProtocolInfo" -> "<Source></Source><Sink>$sinkProtocolInfo</Sink>"
            "GetCurrentConnectionIDs" -> "<ConnectionIDs>0</ConnectionIDs>"
            "GetCurrentConnectionInfo" -> "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo>http-get:*:*:*</ProtocolInfo><PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID><Direction>Input</Direction><Status>OK</Status>"
            else -> null
        }
        if (result == null) { soapFault(client, 401, "Invalid Action"); return }
        val xml = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:${action}Response xmlns:u="$connectionManagerType">$result</u:${action}Response></s:Body></s:Envelope>"""
        respond(client, 200, "text/xml; charset=utf-8", xml)
    }

    private fun handleRenderingSoap(client: Socket, headers: Map<String, String>, body: String) {
        if (wrongService(headers, "RenderingControl")) { soapFault(client, 401, "Invalid Action"); return }
        val action = headers["soapaction"]?.substringAfter('#')?.trim('"')
            ?: soapActionFromBody(body) ?: "Unknown"
        val result: String? = when (action) {
            "GetVolume" -> "<CurrentVolume>$volumePercent</CurrentVolume>"
            "SetVolume" -> {
                val desired = xmlValue(body, "DesiredVolume")?.trim()?.toIntOrNull()
                if (desired == null) { soapFault(client, 402, "Invalid Args"); return }
                volumePercent = desired.coerceIn(0, 100)
                applyVolume(); notifyRendering(); ""
            }
            "GetMute" -> "<CurrentMute>${if (muted) 1 else 0}</CurrentMute>"
            "SetMute" -> {
                val desired = xmlValue(body, "DesiredMute")?.trim()?.lowercase()
                muted = desired == "1" || desired == "true" || desired == "yes"
                applyVolume(); notifyRendering(); ""
            }
            "ListPresets" -> "<CurrentPresetNameList>FactoryDefaults</CurrentPresetNameList>"
            "SelectPreset" -> { volumePercent = 100; muted = false; applyVolume(); notifyRendering(); "" }
            else -> null
        }
        if (result == null) { soapFault(client, 401, "Invalid Action"); return }
        val xml = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:${action}Response xmlns:u="$renderingControlType">$result</u:${action}Response></s:Body></s:Envelope>"""
        respond(client, 200, "text/xml; charset=utf-8", xml, mapOf("EXT" to "", "Server" to SERVER_HEADER))
    }

    /** SUBSCRIBE / UNSUBSCRIBE sur /upnp/event/<service>. */
    private fun handleEventRequest(client: Socket, method: String, name: String, headers: Map<String, String>) {
        val service = when (name.lowercase()) {
            "avtransport" -> avTransportType
            "renderingcontrol" -> renderingControlType
            "connectionmanager" -> connectionManagerType
            else -> null
        }
        if (service == null) { respond(client, 404, "text/plain", "Not found"); return }
        if (method == "UNSUBSCRIBE") {
            if (gena.unsubscribe(headers["sid"])) respond(client, 200, "text/plain", "")
            else respond(client, 412, "text/plain", "")
            return
        }
        val renewal = !headers["sid"].isNullOrBlank()
        val (sid, timeout) = gena.subscribe(service, headers["callback"], headers["sid"], headers["timeout"])
            ?: run { respond(client, 412, "text/plain", ""); return }
        respond(client, 200, "text/plain", "", mapOf("SID" to sid, "TIMEOUT" to "Second-$timeout", "Server" to SERVER_HEADER))
        if (!renewal) gena.notifyOne(sid, initialEvent(service))
    }

    private fun initialEvent(service: String): String = when (service) {
        avTransportType -> GenaEvents.lastChange(avTransportEvent())
        renderingControlType -> GenaEvents.lastChange(renderingEvent())
        else -> GenaEvents.properties(mapOf("SourceProtocolInfo" to "", "SinkProtocolInfo" to sinkProtocolInfo, "CurrentConnectionIDs" to "0"))
    }

    private fun currentTransportActions(): String = when (transportState) {
        "PLAYING" -> "Pause,Stop,Seek"
        "PAUSED_PLAYBACK" -> "Play,Stop,Seek"
        "TRANSITIONING" -> "Stop"
        else -> if (currentUri.isBlank()) "" else "Play"
    }

    private fun avTransportEvent(): String {
        val duration = time(cachedDurationMs.coerceAtLeast(0L) / 1000)
        val uri = GenaEvents.attr(currentUri)
        val meta = GenaEvents.attr(currentMetadata)
        val tracks = if (currentUri.isBlank()) 0 else 1
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">" +
            "<TransportState val=\"$transportState\"/><TransportStatus val=\"${if (lastPlaybackError) "ERROR_OCCURRED" else "OK"}\"/><TransportPlaySpeed val=\"1\"/>" +
            "<CurrentTransportActions val=\"${currentTransportActions()}\"/>" +
            "<NumberOfTracks val=\"$tracks\"/><CurrentTrack val=\"$tracks\"/>" +
            "<AVTransportURI val=\"$uri\"/><CurrentTrackURI val=\"$uri\"/>" +
            "<AVTransportURIMetaData val=\"$meta\"/><CurrentTrackMetaData val=\"$meta\"/>" +
            "<CurrentMediaDuration val=\"$duration\"/><CurrentTrackDuration val=\"$duration\"/>" +
            "<PlaybackStorageMedium val=\"NETWORK\"/><CurrentPlayMode val=\"NORMAL\"/>" +
            "</InstanceID></Event>"
    }

    private fun renderingEvent() =
        "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">" +
            "<Volume channel=\"Master\" val=\"$volumePercent\"/><Mute channel=\"Master\" val=\"${if (muted) 1 else 0}\"/>" +
            "<PresetNameList val=\"FactoryDefaults\"/></InstanceID></Event>"

    private fun notifyAvTransport() = gena.notifyAll(avTransportType, GenaEvents.lastChange(avTransportEvent()))
    private fun notifyRendering() = gena.notifyAll(renderingControlType, GenaEvents.lastChange(renderingEvent()))
    private fun applyVolume() { mainHandler.post { player?.volume = if (muted) 0f else volumePercent / 100f } }

    /** Nom de l'action SOAP quand l'en-tête SOAPACTION manque (préfixe d'espace de noms quelconque). */
    private fun soapActionFromBody(body: String): String? =
        Regex("<(?:[A-Za-z0-9_]+:)?([A-Za-z0-9]+)\\s+xmlns(?::[A-Za-z0-9_]+)?=\"urn:schemas-upnp-org:service:").find(body)?.groupValues?.getOrNull(1)

    private fun soapFault(client: Socket, code: Int, description: String) {
        val xml = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>$code</errorCode><errorDescription>$description</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"""
        respond(client, 500, "text/xml; charset=utf-8", xml, mapOf("EXT" to "", "Server" to SERVER_HEADER))
    }

    private fun startPlayback() {
        val uri = currentUri
        if (uri.isBlank()) {
            transportState = "STOPPED"
            Diag.w(TAG, "Play ignored: CurrentURI is empty")
            return
        }
        lastPlaybackError = false
        recoveryAttempts = 0
        _status.update { it.copy(playbackError = null) }
        transportState = "TRANSITIONING"
        mainHandler.post {
            val activePlayer = player
            if (activePlayer == null) {
                transportState = "STOPPED"
                Diag.e(TAG, "Unable to play: ExoPlayer is not attached")
                return@post
            }
            try {
                val loadedUri = activePlayer.currentMediaItem?.localConfiguration?.uri?.toString()
                if (loadedUri == uri && activePlayer.mediaItemCount > 0) {
                    Diag.i(TAG, "Resuming DLNA playback: $uri")
                    if (activePlayer.playbackState == Player.STATE_IDLE) activePlayer.prepare()
                    if (activePlayer.playbackState == Player.STATE_ENDED) activePlayer.seekTo(0)
                    activePlayer.play()
                } else {
                    Diag.i(TAG, "Starting DLNA playback: $uri")
                    activePlayer.setMediaItem(MediaItem.fromUri(uri))
                    activePlayer.prepare()
                    activePlayer.playWhenReady = true
                }
                _status.update { it.copy(hasMedia = true) }
            } catch (e: Exception) {
                transportState = "STOPPED"
                Diag.e(TAG, "Unable to start playback", e)
            }
        }
    }

    private fun pausePlayback() {
        mainHandler.post {
            try {
                val p = player ?: return@post
                if (p.mediaItemCount == 0) return@post // rien à mettre en pause : l'état ne change pas
                p.pause()
                transportState = "PAUSED_PLAYBACK"
            } catch (e: Exception) {
                Diag.e(TAG, "Unable to pause playback", e)
            }
        }
    }

    private fun stopPlayback() {
        mainHandler.post {
            try {
                player?.stop()
                player?.clearMediaItems()
            } catch (e: Exception) {
                Diag.e(TAG, "Unable to stop playback", e)
            }
            transportState = "STOPPED"
            _status.update { it.copy(hasMedia = false, isPlaying = false) }
        }
    }

    private fun seekPlayback(positionMs: Long) {
        cachedPositionMs = positionMs
        mainHandler.post {
            try {
                player?.seekTo(positionMs)
            } catch (e: Exception) {
                Diag.e(TAG, "Unable to seek playback", e)
            }
        }
    }

    /**
     * Découverte SSDP (UDP 1900). La socket est inscrite au groupe multicast sur les interfaces
     * présentes à son ouverture : après un changement de réseau, [checkNetworkChange] la ferme et
     * cette boucle la rouvre sur les nouvelles interfaces. Même chose après une erreur.
     */
    private fun runSsdpServer() {
        var failures = 0
        while (running.get()) {
            try {
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(1900))
                    val group = InetSocketAddress(InetAddress.getByName("239.255.255.250"), 1900)
                    var joined = 0
                    for (nif in lanInterfaces()) {
                        if (nif.inetAddresses.toList().none { it is Inet4Address }) continue
                        if (runCatching { joinGroup(group, nif) }.isSuccess) joined++
                    }
                    if (joined == 0) joinGroup(InetAddress.getByName("239.255.255.250"))
                    broadcast = true
                }
                ssdpSocket = socket
                Diag.i(TAG, "SSDP listening (${localIp()})")
                _status.update { it.copy(dlna = "Disponible sur le réseau") }
                failures = 0
                val buffer = ByteArray(8192)
                while (running.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val request = String(packet.data, 0, packet.length, Charsets.US_ASCII)
                    if (request.startsWith("M-SEARCH", true) && request.contains("ssdp:discover", true)) {
                        val st = Regex("(?im)^ST:\\s*(.+)$").find(request)?.groupValues?.get(1)?.trim() ?: "ssdp:all"
                        val matches = if (st == "ssdp:all") ssdpTargets else ssdpTargets.filter { it.equals(st, ignoreCase = true) }
                        matches.forEach { target ->
                            val response = ssdpResponse(target, ipFor(packet.address))
                            val bytes = response.toByteArray(Charsets.US_ASCII)
                            socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                        }
                    }
                }
            } catch (e: Exception) {
                if (!running.get()) return
                if (ssdpRestartRequested) {
                    // Fermeture volontaire après un changement de réseau : réouverture immédiate.
                    ssdpRestartRequested = false
                    Diag.i(TAG, "SSDP restarting for the new network")
                    continue
                }
                failures++
                _status.update { it.copy(dlna = "Erreur de découverte réseau") }
                Diag.e(TAG, "SSDP error, restarting (attempt $failures)", e)
                runCatching { ssdpSocket?.close() }
                if (!sleepQuietly(minOf(failures, 10) * 1000L)) return
            }
        }
    }

    @Volatile private var ssdpRestartRequested = false

    /** Attend [ms] ; false si le service s'arrête pendant l'attente. */
    private fun sleepQuietly(ms: Long): Boolean =
        try { Thread.sleep(ms); running.get() } catch (_: InterruptedException) { false }

    /** Adresses IPv4 du réseau local actuellement portées par la TV. */
    private fun currentAddresses(): Set<String> = lanInterfaces()
        .flatMap { it.interfaceAddresses }
        .mapNotNull { (it.address as? Inet4Address)?.takeIf { a -> a.isSiteLocalAddress }?.hostAddress }
        .toSet()

    /**
     * Surveille le réseau : Wi-Fi reconnecté, nouvelle adresse IP donnée par la box, passage
     * Wi-Fi ↔ Ethernet. Les événements arrivent souvent en rafale : on attend 2 s qu'ils se calment.
     */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkCheck()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleNetworkCheck()
            override fun onLost(network: Network) = scheduleNetworkCheck()
        }
        runCatching { cm.registerDefaultNetworkCallback(callback); networkCallback = callback }
            .onFailure { Diag.w(TAG, "Network monitoring unavailable", it) }
    }

    private fun scheduleNetworkCheck() {
        mainHandler.removeCallbacks(networkCheck)
        mainHandler.postDelayed(networkCheck, 2000L)
    }

    private fun checkNetworkChange() {
        if (!running.get()) return
        val now = currentAddresses()
        if (now == knownAddresses) return
        val anonymize = { set: Set<String> -> set.joinToString { Diag.sanitize(it) }.ifEmpty { "aucune" } }
        Diag.i(TAG, "Network changed: ${anonymize(knownAddresses)} -> ${anonymize(now)}")
        knownAddresses = now
        if (now.isEmpty()) {
            _status.update { it.copy(dlna = "Hors réseau") }
            return
        }
        // Rouvrir la découverte sur les nouvelles interfaces, puis s'annoncer tout de suite.
        ssdpRestartRequested = true
        runCatching { ssdpSocket?.close() }
        announceNow.offer(Unit)
    }

    /**
     * Annonces « ssdp:alive » : toutes les 90 s, et tout de suite après un changement de réseau
     * ou un redémarrage du serveur HTTP. Chaque annonce part deux fois (l'UDP peut se perdre).
     */
    private fun sendAliveAnnouncements() {
        while (running.get()) {
            if (httpServer == null) {
                if (!sleepQuietly(250)) return
                continue
            }
            repeat(2) { round ->
                try {
                    val address = InetAddress.getByName("239.255.255.250")
                    DatagramSocket().use { socket ->
                        val location = "http://${localIp()}:${httpServer?.localPort ?: 0}/device.xml"
                        ssdpTargets.forEach { target ->
                            val usn = if (target == "upnp:rootdevice") "$uuid::upnp:rootdevice" else if (target == uuid) uuid else "$uuid::$target"
                            val msg = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: $target\r\nNTS: ssdp:alive\r\nUSN: $usn\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: $location\r\nSERVER: Android/1.0 UPnP/1.1 ScreenCast/1.0\r\n\r\n"
                            val bytes = msg.toByteArray(Charsets.US_ASCII)
                            socket.send(DatagramPacket(bytes, bytes.size, address, 1900))
                        }
                    }
                } catch (e: Exception) { Diag.w(TAG, "SSDP notify failed", e) }
                if (round == 0 && !sleepQuietly(300)) return
            }
            try {
                announceNow.poll(90, TimeUnit.SECONDS)
                announceNow.clear()
            } catch (_: InterruptedException) { return }
        }
    }

    private fun sendByeAnnouncements() {
        runCatching {
            DatagramSocket().use { socket ->
                val group = InetAddress.getByName("239.255.255.250")
                ssdpTargets.forEach { target ->
                    val usn = if (target == "upnp:rootdevice") "$uuid::upnp:rootdevice" else if (target == uuid) uuid else "$uuid::$target"
                    val message = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: $target\r\nNTS: ssdp:byebye\r\nUSN: $usn\r\n\r\n"
                    val bytes = message.toByteArray(Charsets.US_ASCII)
                    socket.send(DatagramPacket(bytes, bytes.size, group, 1900))
                }
            }
        }.onFailure { Diag.w(TAG, "Unable to send SSDP byebye", it) }
    }

    private fun ssdpResponse(st: String, ip: String = localIp()): String {
        val port = httpServer?.localPort ?: 0
        val usn = when (st) {
            "upnp:rootdevice" -> "$uuid::upnp:rootdevice"
            deviceType, avTransportType, renderingControlType, connectionManagerType -> "$uuid::$st"
            else -> uuid
        }
        return "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: http://$ip:$port/device.xml\r\nSERVER: Android/1.0 UPnP/1.1 ScreenCast/1.0\r\nST: $st\r\nUSN: $usn\r\n\r\n"
    }

    private fun deviceDescription(port: Int, ip: String = localIp()) = """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>
<URLBase>http://$ip:$port/</URLBase><device><deviceType>$deviceType</deviceType><friendlyName>TV</friendlyName><manufacturer>ScreenCast</manufacturer><modelDescription>ScreenCast TV receiver</modelDescription><modelName>ScreenCast TV</modelName><modelNumber>1.0.0</modelNumber><serialNumber>${uuid.removePrefix("uuid:").take(8)}</serialNumber><UDN>$uuid</UDN>
<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
<iconList><icon><mimetype>image/png</mimetype><width>120</width><height>120</height><depth>24</depth><url>/icon.png</url></icon></iconList>
<serviceList><service><serviceType>$avTransportType</serviceType><serviceId>urn:upnp-org:serviceId:AVTransport</serviceId><SCPDURL>/avtransport.xml</SCPDURL><controlURL>/upnp/control/avtransport</controlURL><eventSubURL>/upnp/event/avtransport</eventSubURL></service>
<service><serviceType>$renderingControlType</serviceType><serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId><SCPDURL>/renderingcontrol.xml</SCPDURL><controlURL>/upnp/control/renderingcontrol</controlURL><eventSubURL>/upnp/event/renderingcontrol</eventSubURL></service>
<service><serviceType>$connectionManagerType</serviceType><serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId><SCPDURL>/connectionmanager.xml</SCPDURL><controlURL>/upnp/control/connectionmanager</controlURL><eventSubURL>/upnp/event/connectionmanager</eventSubURL></service></serviceList>
</device></root>"""

    private fun avTransportScpd(): String {
        val actions = listOf(
            "SetAVTransportURI" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("CurrentURI","in","AVTransportURI"), Triple("CurrentURIMetaData","in","AVTransportURIMetaData")),
            "SetNextAVTransportURI" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("NextURI","in","AVTransportURI"), Triple("NextURIMetaData","in","AVTransportURIMetaData")),
            "Play" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("Speed","in","TransportPlaySpeed")),
            "Pause" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID")),
            "Stop" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID")),
            "Seek" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("Unit","in","A_ARG_TYPE_SeekMode"), Triple("Target","in","A_ARG_TYPE_SeekTarget")),
            "GetTransportInfo" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("CurrentTransportState","out","TransportState"), Triple("CurrentTransportStatus","out","TransportStatus"), Triple("CurrentSpeed","out","TransportPlaySpeed")),
            "GetPositionInfo" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("Track","out","CurrentTrack"), Triple("TrackDuration","out","CurrentTrackDuration"), Triple("TrackMetaData","out","CurrentTrackMetaData"), Triple("TrackURI","out","CurrentTrackURI"), Triple("RelTime","out","RelativeTimePosition"), Triple("AbsTime","out","AbsoluteTimePosition"), Triple("RelCount","out","RelativeCounterPosition"), Triple("AbsCount","out","AbsoluteCounterPosition")),
            "GetMediaInfo" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("NrTracks","out","NumberOfTracks"), Triple("MediaDuration","out","CurrentMediaDuration"), Triple("CurrentURI","out","AVTransportURI"), Triple("CurrentURIMetaData","out","AVTransportURIMetaData"), Triple("NextURI","out","NextAVTransportURI"), Triple("NextURIMetaData","out","NextAVTransportURIMetaData"), Triple("PlayMedium","out","PlaybackStorageMedium"), Triple("RecordMedium","out","RecordStorageMedium"), Triple("WriteStatus","out","RecordMediumWriteStatus")),
            "GetDeviceCapabilities" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("PlayMedia","out","PossiblePlaybackStorageMedia"), Triple("RecMedia","out","PossibleRecordStorageMedia"), Triple("RecQualityModes","out","PossibleRecordQualityModes")),
            "GetTransportSettings" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("PlayMode","out","CurrentPlayMode"), Triple("RecQualityMode","out","CurrentRecordQualityMode")),
            "GetCurrentTransportActions" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("Actions","out","CurrentTransportActions")),
            "SetPlayMode" to listOf(Triple("InstanceID","in","A_ARG_TYPE_InstanceID"), Triple("NewPlayMode","in","CurrentPlayMode"))
        )
        val actionXml = actions.joinToString("") { (name, args) ->
            "<action><name>$name</name><argumentList>" + args.joinToString("") { (arg, direction, state) ->
                "<argument><name>$arg</name><direction>$direction</direction><relatedStateVariable>$state</relatedStateVariable></argument>"
            } + "</argumentList></action>"
        }
        val stateNames = listOf(
            "A_ARG_TYPE_InstanceID","A_ARG_TYPE_SeekMode","A_ARG_TYPE_SeekTarget","TransportState","TransportStatus",
            "TransportPlaySpeed","CurrentTrack","CurrentTrackDuration","CurrentTrackMetaData","CurrentTrackURI",
            "RelativeTimePosition","AbsoluteTimePosition","RelativeCounterPosition","AbsoluteCounterPosition",
            "NumberOfTracks","CurrentMediaDuration","AVTransportURI","AVTransportURIMetaData","NextAVTransportURI",
            "NextAVTransportURIMetaData","PlaybackStorageMedium","RecordStorageMedium","RecordMediumWriteStatus",
            "PossiblePlaybackStorageMedia","PossibleRecordStorageMedia","PossibleRecordQualityModes","CurrentPlayMode",
            "CurrentRecordQualityMode","CurrentTransportActions"
        )
        val stateXml = "<stateVariable sendEvents=\"yes\"><name>LastChange</name><dataType>string</dataType></stateVariable>" +
            stateNames.joinToString("") { "<stateVariable sendEvents=\"no\"><name>$it</name><dataType>string</dataType></stateVariable>" }
        return """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>$actionXml</actionList><serviceStateTable>$stateXml</serviceStateTable></scpd>"""
    }

    private fun connectionManagerScpd(): String {
        val actions = listOf(
            "GetProtocolInfo" to listOf(Triple("Source","out","SourceProtocolInfo"), Triple("Sink","out","SinkProtocolInfo")),
            "GetCurrentConnectionIDs" to listOf(Triple("ConnectionIDs","out","CurrentConnectionIDs")),
            "GetCurrentConnectionInfo" to listOf(Triple("ConnectionID","in","A_ARG_TYPE_ConnectionID"), Triple("RcsID","out","A_ARG_TYPE_RcsID"), Triple("AVTransportID","out","A_ARG_TYPE_AVTransportID"), Triple("ProtocolInfo","out","A_ARG_TYPE_ProtocolInfo"), Triple("PeerConnectionManager","out","A_ARG_TYPE_ConnectionManager"), Triple("PeerConnectionID","out","A_ARG_TYPE_ConnectionID"), Triple("Direction","out","A_ARG_TYPE_Direction"), Triple("Status","out","A_ARG_TYPE_ConnectionStatus"))
        )
        val actionXml = actions.joinToString("") { (name, args) ->
            "<action><name>$name</name><argumentList>" + args.joinToString("") { (arg, direction, state) ->
                "<argument><name>$arg</name><direction>$direction</direction><relatedStateVariable>$state</relatedStateVariable></argument>"
            } + "</argumentList></action>"
        }
        val evented = setOf("SourceProtocolInfo", "SinkProtocolInfo", "CurrentConnectionIDs")
        val states = listOf("SourceProtocolInfo","SinkProtocolInfo","CurrentConnectionIDs","A_ARG_TYPE_ConnectionID","A_ARG_TYPE_RcsID","A_ARG_TYPE_AVTransportID","A_ARG_TYPE_ProtocolInfo","A_ARG_TYPE_ConnectionManager","A_ARG_TYPE_Direction","A_ARG_TYPE_ConnectionStatus")
        val stateXml = states.joinToString("") { "<stateVariable sendEvents=\"${if (it in evented) "yes" else "no"}\"><name>$it</name><dataType>string</dataType></stateVariable>" }
        return """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>$actionXml</actionList><serviceStateTable>$stateXml</serviceStateTable></scpd>"""
    }

    private fun renderingControlScpd(): String {
        val instance = Triple("InstanceID", "in", "A_ARG_TYPE_InstanceID")
        val channel = Triple("Channel", "in", "A_ARG_TYPE_Channel")
        val actions = listOf(
            "ListPresets" to listOf(instance, Triple("CurrentPresetNameList", "out", "PresetNameList")),
            "SelectPreset" to listOf(instance, Triple("PresetName", "in", "A_ARG_TYPE_PresetName")),
            "GetMute" to listOf(instance, channel, Triple("CurrentMute", "out", "Mute")),
            "SetMute" to listOf(instance, channel, Triple("DesiredMute", "in", "Mute")),
            "GetVolume" to listOf(instance, channel, Triple("CurrentVolume", "out", "Volume")),
            "SetVolume" to listOf(instance, channel, Triple("DesiredVolume", "in", "Volume"))
        )
        val actionXml = actions.joinToString("") { (name, args) ->
            "<action><name>$name</name><argumentList>" + args.joinToString("") { (arg, direction, state) ->
                "<argument><name>$arg</name><direction>$direction</direction><relatedStateVariable>$state</relatedStateVariable></argument>"
            } + "</argumentList></action>"
        }
        val stateXml = "<stateVariable sendEvents=\"yes\"><name>LastChange</name><dataType>string</dataType></stateVariable>" +
            "<stateVariable sendEvents=\"no\"><name>PresetNameList</name><dataType>string</dataType></stateVariable>" +
            "<stateVariable sendEvents=\"no\"><name>Mute</name><dataType>boolean</dataType></stateVariable>" +
            "<stateVariable sendEvents=\"no\"><name>Volume</name><dataType>ui2</dataType><allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange></stateVariable>" +
            "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_Channel</name><dataType>string</dataType><allowedValueList><allowedValue>Master</allowedValue></allowedValueList></stateVariable>" +
            "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>" +
            "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_PresetName</name><dataType>string</dataType><allowedValueList><allowedValue>FactoryDefaults</allowedValue></allowedValueList></stateVariable>"
        return """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>$actionXml</actionList><serviceStateTable>$stateXml</serviceStateTable></scpd>"""
    }

    /** HEAD : mêmes en-têtes que GET, sans corps (certains contrôleurs vérifient ainsi l'icône ou la description). */
    private fun respondHead(socket: Socket, path: String, port: Int) {
        val (type, bytes) = when (path) {
            "/device.xml" -> "text/xml; charset=utf-8" to deviceDescription(port, socket.localAddress?.hostAddress?.takeIf { socket.localAddress is Inet4Address } ?: localIp()).toByteArray()
            "/avtransport.xml" -> "text/xml; charset=utf-8" to avTransportScpd().toByteArray()
            "/renderingcontrol.xml" -> "text/xml; charset=utf-8" to renderingControlScpd().toByteArray()
            "/connectionmanager.xml" -> "text/xml; charset=utf-8" to connectionManagerScpd().toByteArray()
            "/icon.png" -> "image/png" to iconPng
            else -> { respond(socket, 404, "text/plain", ""); return }
        }
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.flush()
    }

    private fun respond(socket: Socket, code: Int, type: String, body: String, extra: Map<String,String> = emptyMap()) =
        respond(socket, code, type, body.toByteArray(Charsets.UTF_8), extra)

    private fun respond(socket: Socket, code: Int, type: String, bytes: ByteArray, extra: Map<String,String> = emptyMap()) {
        val out = BufferedOutputStream(socket.getOutputStream())
        val reason = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"; 412 -> "Precondition Failed"; 500 -> "Internal Server Error"; else -> "Error" }
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n".toByteArray())
        extra.forEach { (k,v) -> out.write("$k: $v\r\n".toByteArray()) }
        out.write("\r\n".toByteArray()); out.write(bytes); out.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val out = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.isEmpty()) null else out.toString()
            if (b == 10) break
            if (b != 13 && out.length < 8192) out.append(b.toChar())
        }
        return out.toString()
    }
    /** Corps HTTP envoyé « par morceaux » (Transfer-Encoding: chunked), limité à MAX_BODY. */
    private fun readChunked(input: BufferedInputStream): String {
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < MAX_BODY) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size <= 0) { readLine(input); break }
            val chunk = ByteArray(minOf(size, MAX_BODY - out.size()))
            readFully(input, chunk); out.write(chunk)
            if (chunk.size < size) break
            readLine(input) // CRLF après le morceau
        }
        return out.toString("UTF-8")
    }

    private fun readFully(input: BufferedInputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) { val n = input.read(bytes, offset, bytes.size-offset); if (n < 0) break; offset += n }
    }
    /** Titre lisible : dc:title des métadonnées DIDL-Lite, sinon le nom du fichier de l'URL. */
    private fun mediaTitleFor(uri: String, metadata: String): String? {
        xmlValue(metadata, "title")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(120) }
        val segment = runCatching { android.net.Uri.parse(uri).lastPathSegment }.getOrNull() ?: return null
        val name = segment.substringBeforeLast('.').replace('_', ' ').replace('+', ' ').trim()
        if (name.length !in 2..120 || !name.any(Char::isLetter)) return null
        // Noms techniques (« playlist », « index », identifiants…) : l'écran affichera simplement « Vidéo ».
        if (name.lowercase() in GENERIC_MEDIA_NAMES) return null
        if (Regex("^[0-9a-fA-F-]{16,}$").matches(name)) return null          // UUID, empreinte
        if (!name.contains(' ') && name.count(Char::isDigit) * 3 > name.length) return null // ex. « x36xhzz », « a1b2c3d4 »
        return name
    }

    private fun xmlValue(xml: String, name: String): String? =
        Regex("<(?:[A-Za-z0-9_]+:)?$name(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_]+:)?$name>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)?.groupValues?.get(1)?.let { xmlUnescape(it) }

    /** Décode les entités XML en un seul passage (&amp; en dernier n'est jamais redécodé). */
    private fun xmlUnescape(text: String): String =
        Regex("&(#x[0-9A-Fa-f]+|#[0-9]+|amp|lt|gt|quot|apos);").replace(text) { m ->
            when (val e = m.groupValues[1]) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"
                else -> runCatching {
                    val code = if (e.startsWith("#x")) e.substring(2).toInt(16) else e.substring(1).toInt()
                    String(Character.toChars(code))
                }.getOrDefault(m.value)
            }
        }
    private fun xmlEscape(value: String) = value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
    /**
     * Convertit une cible UPnP en millisecondes.
     * Accepte "H+:MM:SS", "H+:MM:SS.mmm", "H+:MM:SS.F0/F1" et "MM:SS[.mmm]".
     */
    internal fun parseUpnpTimeMs(raw: String): Long? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val parts = value.split(":")
        if (parts.size !in 2..3) return null
        val hours = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
        val minutes = parts[parts.size - 2].toLongOrNull() ?: return null
        val secPart = parts.last()
        val seconds: Double = if (secPart.contains('/')) {
            // Forme fractionnaire DLNA "SS.F0/F1"
            val whole = secPart.substringBefore('.').toLongOrNull() ?: return null
            val frac = secPart.substringAfter('.', "")
            val num = frac.substringBefore('/').toDoubleOrNull() ?: 0.0
            val den = frac.substringAfter('/').toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
            whole + num / den
        } else {
            secPart.toDoubleOrNull() ?: return null
        }
        if (hours < 0 || minutes < 0 || seconds < 0) return null
        return hours * 3_600_000L + minutes * 60_000L + (seconds * 1000).toLong()
    }

    private fun time(seconds: Long) = "%02d:%02d:%02d".format(seconds/3600, (seconds%3600)/60, seconds%60)
/** Interfaces utilisables (pas de VPN, de pont mobile ou de conteneur). */
    private fun lanInterfaces(): List<NetworkInterface> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { nif ->
            nif.isUp && !nif.isLoopback && !nif.isVirtual &&
                listOf("tun", "ppp", "rmnet", "dummy", "docker", "veth", "p2p").none { nif.name.startsWith(it) }
        }.sortedBy { nif -> if (nif.name.startsWith("eth")) 0 else if (nif.name.startsWith("wlan")) 1 else 2 }
    } catch (_: Exception) { emptyList() }

    private fun localIp(): String = lanInterfaces()
        .flatMap { it.interfaceAddresses }
        .map { it.address }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { it.isSiteLocalAddress && !it.isLinkLocalAddress }
        ?.hostAddress ?: "127.0.0.1"

    /** L'adresse de la TV sur le même sous-réseau que le demandeur (plusieurs interfaces : Ethernet + Wi-Fi…). */
    private fun ipFor(remote: InetAddress?): String {
        val target = (remote as? Inet4Address)?.address ?: return localIp()
        for (nif in lanInterfaces()) for (ia in nif.interfaceAddresses) {
            val local = ia.address as? Inet4Address ?: continue
            val prefix = ia.networkPrefixLength.toInt().coerceIn(0, 32)
            val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
            val a = java.nio.ByteBuffer.wrap(local.address).int
            val b = java.nio.ByteBuffer.wrap(target).int
            if ((a and mask) == (b and mask)) return local.hostAddress ?: continue
        }
        return localIp()
    }

    companion object {
        /** Erreurs réseau passagères : la lecture reprend toute seule (jusqu'à 5 fois : 3 s, 6 s, 9 s, 12 s, 15 s). */
        private val RECOVERABLE_ERRORS = setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
            PlaybackException.ERROR_CODE_TIMEOUT
        )
        private const val MAX_RECOVERY_ATTEMPTS = 5
        /** Noms de fichiers qui ne disent rien sur la vidéo (fréquents en streaming HLS/DASH). */
        private val GENERIC_MEDIA_NAMES = setOf(
            "playlist", "index", "master", "manifest", "main", "stream", "video", "media", "chunklist", "prog index", "mpd", "hls"
        )
        private const val TAG = "ScreenCastDLNA"
        private const val HTTP_PORT = 49595
        private const val MAX_BODY = 256 * 1024
        private const val SERVER_HEADER = "Android/1.0 UPnP/1.0 DLNADOC/1.50 ScreenCast/1.0"
        const val EXTRA_FROM_BOOT = "com.screencast.tv.FROM_BOOT"
    }
}
