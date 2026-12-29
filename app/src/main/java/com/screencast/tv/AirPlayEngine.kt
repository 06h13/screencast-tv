package com.screencast.tv

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/** Événements AirPlay remontés à ScreenCast. Appelés sur les threads du moteur natif (UxPlayEngine) : ne jamais bloquer longtemps. */
interface AirPlayEvents {
    fun onSessionConnected(sessionId: String, source: String) {}
    fun onSessionDisconnected(sessionId: String) {}
    fun onPinRequested(sessionId: String, code: String) {}
    fun onMirrorVideoSetup(sessionId: String) {}
    fun onVideoConfig(sessionId: String, width: Int, height: Int, hevc: Boolean) {}
    fun onVideoData(sessionId: String, data: ByteArray, pts: Long) {}
    fun onVideoTeardown(sessionId: String) {}
    fun onAudioSetup(sessionId: String, mirror: Boolean) {}
    /** Format du son annoncé (moteur libre) : 8 AAC-ELD, 4 AAC-LC, 2 ALAC. */
    fun onAudioFormat(sessionId: String, codec: Int) {}
    fun onAudioData(sessionId: String, data: ByteArray, pts: Long) {}
    fun onAudioTeardown(sessionId: String) {}
    fun onUrlPlay(sessionId: String, url: String, startPosition: Double, clientName: String) {}
    fun onUrlSeek(sessionId: String, seconds: Double) {}
    fun onUrlPlaying(sessionId: String, playing: Boolean) {}
    fun onUrlStop(sessionId: String) {}
}

/** Récepteur AirPlay (implémenté par UxPlayEngine, cœur libre UxPlay). */
interface AirPlayEngine {
    val status: StateFlow<NativeStatus>
    suspend fun startReceivers()
    fun stopReceivers()
    fun reportAirPlayVideoState(sessionId: String, rate: Double, state: String, positionSec: Double, durationSec: Double)
}

/**
 * Résolution annoncée à l'iPhone pour la recopie : celle de l'écran de la TV,
 * plafonnée à 2560×1440 (au-delà, plus de latence pour peu de gain), minimum 1920×1080.
 */
fun mirrorResolution(appContext: Context): Pair<Int, Int> {
    val mode = runCatching {
        appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
            ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.mode
    }.getOrNull()
    var w = maxOf(mode?.physicalWidth ?: 1920, mode?.physicalHeight ?: 1080)
    var h = minOf(mode?.physicalWidth ?: 1920, mode?.physicalHeight ?: 1080)
    if (w > 2560) { h = h * 2560 / w; w = 2560 }
    if (w < 1920 || h < 1080) { w = 1920; h = 1080 }
    return w to h
}

/** État du récepteur AirPlay affiché sur l'accueil. */
data class NativeStatus(val airPlay: String, val mirroring: String, val detail: String? = null)
