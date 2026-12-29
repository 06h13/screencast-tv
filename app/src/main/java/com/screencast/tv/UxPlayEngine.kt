package com.screencast.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Moteur AirPlay libre : cœur d'UxPlay (GPLv3) compilé dans libscreencast_airplay.so (app/src/main/cpp).
 *
 * Gère la recopie d'écran (image + son) et la vidéo AirPlay : le lien envoyé par une appli ou Safari
 * (direct, ou HLS servi en local par le cœur sur http://localhost:<port>/…) est lu par ExoPlayer.
 *
 * Le cœur natif négocie la connexion et déchiffre les flux ; ici on :
 *  - publie les annonces _airplay._tcp / _raop._tcp avec NsdManager ;
 *  - traduit ses rappels en [AirPlayEvents], comme le faisait AirPlayBridge pour l'ancien moteur.
 * Les rappels arrivent sur les threads du moteur : ne jamais y bloquer, ni rappeler le natif directement.
 */
class UxPlayEngine(
    context: Context,
    private val deviceName: String = "TV",
    private val events: AirPlayEvents
) : AirPlayEngine {
    private val appContext = context.applicationContext
    private val _status = MutableStateFlow(NativeStatus("Initialisation…", "En attente du moteur AirPlay"))
    override val status: StateFlow<NativeStatus> = _status
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ScreenCast-UxPlay").apply { isDaemon = true } }
    private val nsd = appContext.getSystemService(NsdManager::class.java)
    private val published = HashMap<String, Published>()   // type → annonce en ligne (thread worker)
    private val openConnections = AtomicInteger(0)
    @Volatile private var clientName = ""
    @Volatile private var started = false
    @Volatile private var mirroring = false

    private class Published(val signature: String, val listener: NsdManager.RegistrationListener)

    override suspend fun startReceivers() = withContext(Dispatchers.IO) {
        val loaded = runCatching { System.loadLibrary("screencast_airplay") }
        if (loaded.isFailure) {
            Diag.e(TAG, "Unable to load libscreencast_airplay", loaded.exceptionOrNull())
            _status.value = NativeStatus("Erreur d'initialisation", "Indisponible", loaded.exceptionOrNull()?.message)
            return@withContext
        }
        val (width, height) = mirrorResolution(appContext)
        val keyFile = File(appContext.filesDir, "airplay-key.pem")
        Diag.i(TAG, "UxPlay display parameters: ${width}x$height@60")
        val port = nativeStart(deviceName, hardwareId(), keyFile.absolutePath, width, height, 60)
        if (port <= 0) {
            Diag.e(TAG, "UxPlay start failed: $port")
            _status.value = NativeStatus("Indisponible", "Indisponible", "Moteur AirPlay libre : erreur $port")
            return@withContext
        }
        started = true
        Diag.i(TAG, "UxPlay receiver listening on port $port")
        _status.value = NativeStatus("Prêt (moteur libre)", "En attente d'un iPhone")
        worker.execute { syncAnnouncements() }
        Unit
    }

    override fun stopReceivers() {
        started = false
        worker.execute {
            published.values.forEach { runCatching { nsd?.unregisterService(it.listener) } }
            published.clear()
        }
        runCatching { nativeStop() }
        finishSession()
        _status.value = NativeStatus("Arrêté", "Arrêté")
    }

    /** Position du lecteur, que l'iPhone interroge chaque seconde pour sa barre de lecture. */
    override fun reportAirPlayVideoState(sessionId: String, rate: Double, state: String, positionSec: Double, durationSec: Double) {
        if (!started) return
        val duration = if (state == "ended" || state == "error") -1.0 else durationSec   // -1 : l'iPhone arrête la vidéo
        runCatching { nativeSetPlaybackInfo(duration, positionSec, rate.toFloat()) }
    }

    // ------------------------------------------------------------------ annonces réseau

    /** Publie / retire les annonces pour qu'elles correspondent à celles préparées par le cœur. */
    private fun syncAnnouncements() {
        val manager = nsd ?: return
        for (which in intArrayOf(SERVICE_AIRPLAY, SERVICE_RAOP)) {
            val service = if (started) nativeGetService(which) else null
            val type = (service?.get(0) as? String)?.removeSuffix(".local")
                ?: if (which == SERVICE_AIRPLAY) "_airplay._tcp" else "_raop._tcp"
            // Le cœur donne le nom DNS complet (« TV._airplay._tcp.local ») ; NsdManager veut seulement « TV ».
            val name = (service?.get(1) as? String)?.removeSuffix(".$type.local")
            val port = service?.get(2) as? Int ?: 0
            val txt = parseTxt(service?.get(3) as? ByteArray)
            val signature = if (service == null) "" else "$name|$port|$txt"
            val current = published[type]
            if (current?.signature == signature) continue
            current?.let { runCatching { manager.unregisterService(it.listener) }; published.remove(type) }
            if (service == null || name == null) continue
            val info = NsdServiceInfo().apply {
                serviceName = name
                serviceType = type
                setPort(port)
                txt.forEach { (k, v) -> setAttribute(k, v) }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) { Diag.i(TAG, "$type registered as ${info.serviceName}") }
                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) { Diag.e(TAG, "$type registration failed: $code") }
                override fun onServiceUnregistered(info: NsdServiceInfo) { Diag.i(TAG, "$type unregistered") }
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) { Diag.w(TAG, "$type unregistration failed: $code") }
            }
            runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
                .onSuccess { published[type] = Published(signature, listener) }
                .onFailure { Diag.e(TAG, "$type registration error", it) }
        }
    }

    /** Champs TXT au format DNS : [longueur]["clé=valeur"]… */
    private fun parseTxt(bytes: ByteArray?): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (bytes == null) return out
        var i = 0
        while (i < bytes.size) {
            val len = bytes[i].toInt() and 0xff
            if (i + 1 + len > bytes.size) break
            val item = String(bytes, i + 1, len, Charsets.UTF_8)
            val eq = item.indexOf('=')
            if (eq > 0) out[item.substring(0, eq)] = item.substring(eq + 1)
            i += 1 + len
        }
        return out
    }

    /** Identifiant d'appareil (format adresse MAC) tiré au hasard une fois, puis conservé. */
    private fun hardwareId(): ByteArray {
        val prefs = appContext.getSharedPreferences("uxplay", Context.MODE_PRIVATE)
        prefs.getString("hw", null)?.let { saved ->
            runCatching { return saved.split(':').map { it.toInt(16).toByte() }.toByteArray() }
        }
        val hw = ByteArray(6).also { SecureRandom().nextBytes(it) }
        hw[0] = ((hw[0].toInt() and 0xFE) or 0x02).toByte()   // adresse « locale », jamais celle d'un vrai matériel
        prefs.edit().putString("hw", hw.joinToString(":") { "%02x".format(it) }).apply()
        return hw
    }

    // ------------------------------------------------------------------ rappels du cœur natif (threads natifs)

    @Suppress("unused") private fun onServicesChanged() { worker.execute { syncAnnouncements() } }

    @Suppress("unused") private fun onClient(deviceId: String?, model: String?, name: String?): Boolean {
        clientName = name?.takeIf { it.isNotBlank() } ?: model.orEmpty()
        Diag.i(TAG, "client: ${clientName.ifBlank { "?" }} (${model ?: "?"})")
        return true
    }

    @Suppress("unused") private fun onConnection(open: Boolean) {
        val count = if (open) openConnections.incrementAndGet() else openConnections.decrementAndGet().coerceAtLeast(0)
        if (open && count == 1) events.onSessionConnected(SESSION, clientName)
        if (!open && count == 0) finishSession()
    }

    @Suppress("unused") private fun onConnectionReset(reason: Int) {
        Diag.w(TAG, "connection reset (reason $reason)")
        finishSession()
        worker.execute { if (started) runCatching { nativeRestartHttpd() } }
    }

    @Suppress("unused") private fun onVideoConfig(h265: Boolean, sourceWidth: Int, sourceHeight: Int, width: Int, height: Int) {
        Diag.i(TAG, "mirror video: ${if (h265) "HEVC" else "H.264"} source ${sourceWidth}x$sourceHeight, display ${width}x$height")
        if (!mirroring) { mirroring = true; events.onMirrorVideoSetup(SESSION) }
        events.onVideoConfig(SESSION, sourceWidth, sourceHeight, h265)
    }

    @Suppress("unused") private fun onVideoData(data: ByteArray, h265: Boolean, ntpRemote: Long) =
        events.onVideoData(SESSION, data, ntpRemote / 1000)

    @Suppress("unused") private fun onVideoReset(type: Int) {
        Diag.i(TAG, "video reset type $type")
        if (mirroring) { mirroring = false; events.onVideoTeardown(SESSION) }
        // 0 = nouvel appareil, 2 = fin de la vidéo AirPlay, 3 = fin du flux HLS.
        if (type == 0 || type == 2 || type == 3) events.onUrlStop(SESSION)
    }

    @Suppress("unused") private fun onUrlPlay(location: String?, startSeconds: Float) {
        if (location.isNullOrBlank()) return
        Diag.i(TAG, "AirPlay video from ${clientName.ifBlank { "?" }} (start ${startSeconds}s)")
        if (mirroring) { mirroring = false; events.onVideoTeardown(SESSION) }
        // Le service lit une position < 1 comme une fraction : le cœur donne toujours des secondes.
        val start = if (startSeconds >= 1f) startSeconds.toDouble() else 0.0
        events.onUrlPlay(SESSION, location, start, clientName)
    }

    @Suppress("unused") private fun onUrlSeek(seconds: Float) = events.onUrlSeek(SESSION, seconds.toDouble())

    @Suppress("unused") private fun onUrlRate(rate: Float) = events.onUrlPlaying(SESSION, rate > 0f)

    @Suppress("unused") private fun onUrlStop() = events.onUrlStop(SESSION)

    @Suppress("unused") private fun onVideoFlush() = Unit

    @Suppress("unused") private fun onAudioFormat(ct: Int, samplesPerFrame: Int, usingScreen: Boolean, isMedia: Boolean) {
        Diag.i(TAG, "audio format ct=$ct spf=$samplesPerFrame screen=$usingScreen media=$isMedia")
        events.onAudioSetup(SESSION, usingScreen)
        events.onAudioFormat(SESSION, ct)
    }

    @Suppress("unused") private fun onAudioData(data: ByteArray, ct: Int, ntpRemote: Long) =
        events.onAudioData(SESSION, data, ntpRemote / 1000)

    @Suppress("unused") private fun onAudioFlush() = Unit

    @Suppress("unused") private fun onVolume(volume: Float) = Unit

    private fun finishSession() {
        openConnections.set(0)
        if (mirroring) { mirroring = false; events.onVideoTeardown(SESSION) }
        events.onAudioTeardown(SESSION)
        events.onSessionDisconnected(SESSION)
    }

    // ------------------------------------------------------------------ natif (android/screencast_jni.c)

    private external fun nativeStart(name: String, hwAddr: ByteArray, keyFile: String, width: Int, height: Int, fps: Int): Int
    private external fun nativeStop()
    private external fun nativeRestartHttpd()
    private external fun nativeGetService(which: Int): Array<Any?>?
    private external fun nativeSetPlaybackInfo(duration: Double, position: Double, rate: Float)

    companion object {
        private const val TAG = "ScreenCastUxPlay"
        private const val SESSION = "uxplay"
        private const val SERVICE_AIRPLAY = 0
        private const val SERVICE_RAOP = 1
    }
}
