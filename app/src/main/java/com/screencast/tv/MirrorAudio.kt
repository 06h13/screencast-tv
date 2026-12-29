package com.screencast.tv

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Lecture du son AirPlay.
 *
 * Le moteur natif embarque FDK-AAC et ALAC : il fournit normalement du PCM 16 bits stéréo 44,1 kHz.
 * Par sécurité, le format est détecté sur les premiers paquets :
 * - paquets « gros » et multiples de 4 octets → PCM ;
 * - sinon → AAC-LC décodé par MediaCodec (comme le faisait l'appli d'origine).
 * Les tailles des premiers paquets sont journalisées (tag ScreenCastAudio) pour diagnostic.
 */
class MirrorAudio {
    private enum class Mode { UNKNOWN, PCM, AAC, AAC_ELD }

    private val queue = LinkedBlockingQueue<ByteArray>(400)
    @Volatile private var running = true
    @Volatile private var generation = 0
    @Volatile private var logged = 0
    /** Format annoncé par le moteur (null = détection automatique, moteur d'origine). */
    @Volatile private var forced: Mode? = null
    private val worker = Thread({ loop() }, "ScreenCast-MirrorAudio").apply { isDaemon = true; start() }

    fun start() { generation++; queue.clear(); logged = 0 }

    /**
     * Format connu à l'avance (moteur UxPlay) : ct = 8 AAC-ELD (recopie d'écran), 4 AAC-LC, 2 ALAC.
     * Relance la lecture avec le bon décodeur.
     */
    fun setCodec(ct: Int) {
        forced = when (ct) { 8 -> Mode.AAC_ELD; 4 -> Mode.AAC; else -> null }
        if (forced == null) Diag.w(TAG, "audio codec ct=$ct non pris en charge pour l'instant")
        start()
    }
    fun stop() { generation++; queue.clear() }
    fun release() { running = false; worker.interrupt() }

    fun onPacket(data: ByteArray) {
        if (logged < 6) {
            logged++
            val head = data.take(8).joinToString(" ") { "%02x".format(it) }
            Diag.i(TAG, "audio packet #$logged size=${data.size} head=$head")
        }
        // Retard accumulé (réseau irrégulier) : on jette les paquets en trop pour rester synchronisé avec l'image.
        if (queue.size > MAX_BACKLOG) {
            while (queue.size > TARGET_BACKLOG) queue.poll()
            Diag.w(TAG, "audio backlog trimmed")
        }
        if (!queue.offer(data)) { queue.poll(); queue.offer(data) }
    }

    private fun loop() {
        var track: AudioTrack? = null
        var codec: MediaCodec? = null
        var mode = Mode.UNKNOWN
        var gen = generation
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                if (gen != generation) {
                    gen = generation
                    codec?.let { runCatching { it.stop() }; runCatching { it.release() } }; codec = null
                    track?.let { runCatching { it.stop() }; runCatching { it.release() } }; track = null
                    mode = Mode.UNKNOWN
                }
                val packet = queue.poll(20, TimeUnit.MILLISECONDS) ?: continue
                if (mode == Mode.UNKNOWN) {
                    mode = forced ?: if (packet.size >= 512 && packet.size % 4 == 0) Mode.PCM else Mode.AAC
                    Diag.i(TAG, "audio mode detected: $mode")
                    track = buildTrack()
                    if (mode != Mode.PCM) codec = buildAacDecoder(eld = mode == Mode.AAC_ELD)
                }
                val t = track ?: continue
                if (mode == Mode.PCM) {
                    t.write(packet, 0, packet.size)
                } else {
                    val c = codec ?: continue
                    val index = c.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = c.getInputBuffer(index)
                        if (buffer != null && packet.size <= buffer.capacity()) {
                            buffer.clear(); buffer.put(packet)
                            c.queueInputBuffer(index, 0, packet.size, 0, 0)
                        } else c.queueInputBuffer(index, 0, 0, 0, 0)
                    }
                    while (true) {
                        val out = c.dequeueOutputBuffer(info, 0)
                        if (out >= 0) {
                            val buf = c.getOutputBuffer(out)
                            if (buf != null && info.size > 0) {
                                val pcm = ByteArray(info.size)
                                buf.position(info.offset); buf.get(pcm)
                                t.write(pcm, 0, pcm.size)
                            }
                            c.releaseOutputBuffer(out, false)
                        } else if (out == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Diag.e(TAG, "audio error", e)
                generation++
            }
        }
        codec?.let { runCatching { it.release() } }
        track?.let { runCatching { it.release() } }
    }

    private fun buildTrack(): AudioTrack {
        val rate = 44_100
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min * 2, 16 * 1024))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }
    }

    private fun buildAacDecoder(eld: Boolean): MediaCodec {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44_100, 2).apply {
            if (eld) {
                // AAC-ELD 44,1 kHz stéréo, 480 échantillons par trame : format de la recopie d'écran AirPlay.
                setInteger(MediaFormat.KEY_AAC_PROFILE, 39)
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00)))
            } else {
                setInteger(MediaFormat.KEY_AAC_PROFILE, 2) // AAC-LC, comme l'appli d'origine
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(byteArrayOf(0x12, 0x10)))
            }
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply { configure(format, null, null, 0); start() }
    }

    companion object {
        private const val TAG = "ScreenCastAudio"
        /** ~10 ms par paquet : au-delà de ~300 ms de retard, on revient à ~80 ms. */
        private const val MAX_BACKLOG = 30
        private const val TARGET_BACKLOG = 8
    }
}
