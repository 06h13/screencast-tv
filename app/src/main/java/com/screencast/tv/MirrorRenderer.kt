package com.screencast.tv

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Décodeur de la recopie d'écran AirPlay (H.264 ou HEVC) vers une Surface.
 *
 * - Les trames arrivent depuis le moteur natif ; on garde en cache le groupe d'images depuis la
 *   dernière image clé (+ SPS/PPS) pour pouvoir (re)démarrer le décodeur à tout moment,
 *   par exemple quand la surface plein écran apparaît après le début de la recopie.
 * - Un seul thread possède le MediaCodec.
 */
class MirrorRenderer {
    private val lock = Object()
    private var mime = MediaFormat.MIMETYPE_VIDEO_AVC
    private var hevc = false
    private var width = 1920
    private var height = 1080
    private var surface: Surface? = null
    private var active = false
    private var needsRestart = false
    private var waitingForKey = true

    private val gop = ArrayList<ByteArray>()
    private var gopBytes = 0L
    private var gopOverflow = false
    private var lastConfig: ByteArray? = null

    /** Type du décodeur en marche (null si arrêté) et support des changements de taille à chaud. */
    @Volatile private var codecMime: String? = null
    @Volatile private var codecAdaptive = false
    /** Mesure : début de la recopie → première image affichée. */

    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = true
    private val worker = Thread({ loop() }, "ScreenCast-MirrorDecoder").apply { isDaemon = true; start() }

    fun configure(w: Int, h: Int, isHevc: Boolean) = synchronized(lock) {
        val newMime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        hevc = isHevc
        mime = newMime
        if (w > 0 && h > 0) { width = w; height = h }
        // Rotation / nouvelle taille : un décodeur « adaptatif » suit le changement tout seul
        // (les nouveaux SPS/PPS arrivent dans le flux). On évite ainsi un redémarrage complet.
        val keep = active && codecMime == newMime && codecAdaptive && surface != null
        Diag.i(TAG, "Mirror config ${width}x$height ${if (hevc) "HEVC" else "H.264"}${if (keep) " (decoder kept)" else ""}")
        active = true
        if (!keep) needsRestart = true
    }

    fun onFrame(raw: ByteArray) {
        val data = Nal.toAnnexB(raw)
        val (hasConfig, hasKey) = Nal.scan(data, hevc)
        synchronized(lock) {
            if (!active) { active = true; needsRestart = true }
            when {
                hasConfig && hasKey -> { resetGop(); addGop(data); lastConfig = null }
                hasConfig -> { resetGop(); lastConfig = data; addGop(data) }
                hasKey -> { resetGop(); lastConfig?.let { addGop(it) }; addGop(data) }
                else -> if (gop.isNotEmpty() && !gopOverflow) addGop(data)
            }
            if (surface == null || needsRestart) return
            if (waitingForKey) {
                if (!hasKey && !hasConfig) return
                waitingForKey = false
            }
            if (queue.size > MAX_QUEUE) {
                // Décodeur en retard : on repart de la dernière image clé.
                Diag.w(TAG, "Mirror decoder overloaded, restarting from last key frame")
                needsRestart = true
                return
            }
            queue.offer(data)
        }
    }

    fun setSurface(value: Surface?) = synchronized(lock) {
        if (surface === value) return@synchronized
        surface = value
        needsRestart = true
    }

    fun stop() = synchronized(lock) {
        active = false
        resetGop()
        lastConfig = null
        needsRestart = true
    }

    fun release() { running = false; worker.interrupt() }

    private fun resetGop() { gop.clear(); gopBytes = 0; gopOverflow = false }
    private fun addGop(d: ByteArray) {
        if (gop.size >= MAX_GOP_FRAMES || gopBytes + d.size > MAX_GOP_BYTES) { gopOverflow = true; return }
        gop.add(d); gopBytes += d.size
    }

    private fun loop() {
        var codec: MediaCodec? = null
        val info = MediaCodec.BufferInfo()
        var ptsUs = 0L
        while (running) {
            try {
                var restart = false
                var targetSurface: Surface? = null
                var format: MediaFormat? = null
                var replay: List<ByteArray> = emptyList()
                synchronized(lock) {
                    if (needsRestart) {
                        restart = true
                        needsRestart = false
                        queue.clear()
                        targetSurface = surface?.takeIf { it.isValid && active }
                        if (targetSurface != null) {
                            format = MediaFormat.createVideoFormat(mime, width, height).apply {
                                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 2 * 1024 * 1024))
                                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                                // Taille maximale : permet la rotation portrait/paysage sans redémarrer le décodeur.
                                val maxDim = maxOf(1920, width, height)
                                setInteger(MediaFormat.KEY_MAX_WIDTH, maxDim)
                                setInteger(MediaFormat.KEY_MAX_HEIGHT, maxDim)
                            }
                            replay = ArrayList(gop)
                            waitingForKey = replay.isEmpty()
                        }
                    }
                }
                if (restart) {
                    codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
                    codec = null
                    codecMime = null
                    val s = targetSurface
                    val f = format
                    if (s != null && f != null) {
                        val created = MediaCodec.createDecoderByType(mime)
                        codecAdaptive = runCatching {
                            created.codecInfo.getCapabilitiesForType(mime)
                                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback)
                        }.getOrDefault(false)
                        try {
                            created.configure(f, s, null, 0)
                        } catch (e: Exception) {
                            // Certains décodeurs refusent la taille maximale : on réessaie sans.
                            Diag.w(TAG, "Decoder rejected max size, retrying without", e)
                            created.reset()
                            val plain = MediaFormat.createVideoFormat(mime, f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT)).apply {
                                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                            }
                            created.configure(plain, s, null, 0)
                            codecAdaptive = false
                        }
                        created.start()
                        // Android 12+ : cadence d'affichage alignée sur la recopie (60 i/s),
                        // uniquement si le changement est invisible (pas d'écran noir).
                        if (Build.VERSION.SDK_INT >= 31) runCatching {
                            s.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
                        }
                        codec = created
                        codecMime = mime
                        Diag.i(TAG, "Mirror decoder started ($mime ${width}x$height, ${replay.size} cached frames, adaptive=$codecAdaptive)")
                        replay.forEach { queue.offer(it) }
                    }
                }
                val c = codec
                if (c == null) { Thread.sleep(20); continue }
                val frame = queue.poll(10, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    var index = -1
                    var attempts = 0
                    while (running && attempts < 50) {
                        index = c.dequeueInputBuffer(5_000)
                        if (index >= 0) break
                        drain(c, info)
                        attempts++
                    }
                    if (index >= 0) {
                        val buffer = c.getInputBuffer(index)
                        if (buffer != null && frame.size <= buffer.capacity()) {
                            buffer.clear(); buffer.put(frame)
                            c.queueInputBuffer(index, 0, frame.size, ptsUs, 0)
                        } else {
                            c.queueInputBuffer(index, 0, 0, ptsUs, 0)
                        }
                        ptsUs += 16_666
                    }
                }
                drain(c, info)
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Diag.e(TAG, "Mirror decoder error", e)
                codec?.let { runCatching { it.release() } }
                codec = null
                codecMime = null
                synchronized(lock) { needsRestart = true }
                runCatching { Thread.sleep(300) }
            }
        }
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
    }

    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val out = c.dequeueOutputBuffer(info, 0)
            when {
                out >= 0 -> {
                    c.releaseOutputBuffer(out, true)
                }
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportOutputSize(c.outputFormat)
                else -> Unit // buffers changed
            }
        }
    }

    /**
     * Taille réelle de l'image décodée (zone utile, hors marges d'alignement). Elle change quand
     * l'appareil pivote, même si la configuration AirPlay annoncée au départ ne bouge pas.
     */
    private fun reportOutputSize(f: MediaFormat) {
        val w = if (f.containsKey("crop-right") && f.containsKey("crop-left"))
            f.getInteger("crop-right") - f.getInteger("crop-left") + 1
        else if (f.containsKey(MediaFormat.KEY_WIDTH)) f.getInteger(MediaFormat.KEY_WIDTH) else 0
        val h = if (f.containsKey("crop-bottom") && f.containsKey("crop-top"))
            f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
        else if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT) else 0
        if (w <= 0 || h <= 0) return
        Diag.i(TAG, "Mirror output size ${w}x$h")
        onOutputSize?.invoke(w, h)
    }

    /** Appelé (fil du décodeur) quand la taille de l'image décodée change. */
    @Volatile var onOutputSize: ((Int, Int) -> Unit)? = null

    /** Outils NAL (Annex-B). */
    object Nal {
        fun isAnnexB(d: ByteArray): Boolean =
            d.size > 4 && d[0].toInt() == 0 && d[1].toInt() == 0 &&
                (d[2].toInt() == 1 || (d[2].toInt() == 0 && d[3].toInt() == 1))

        /** Convertit un flux préfixé par longueurs (4 octets) en Annex-B si nécessaire. */
        fun toAnnexB(d: ByteArray): ByteArray {
            if (isAnnexB(d)) return d
            val out = ByteArrayOutputStream(d.size + 32)
            var i = 0
            while (i + 4 <= d.size) {
                val len = ((d[i].toInt() and 0xff) shl 24) or ((d[i + 1].toInt() and 0xff) shl 16) or
                    ((d[i + 2].toInt() and 0xff) shl 8) or (d[i + 3].toInt() and 0xff)
                i += 4
                if (len <= 0 || i + len > d.size) return d
                out.write(START_CODE, 0, 4); out.write(d, i, len)
                i += len
            }
            return if (i == d.size) out.toByteArray() else d
        }

        /** Retourne (contient SPS/PPS/VPS, contient une image clé). */
        fun scan(d: ByteArray, hevc: Boolean): Pair<Boolean, Boolean> {
            var config = false
            var key = false
            var i = 0
            while (i + 3 < d.size) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                    val h = d[i + 3].toInt() and 0xff
                    if (hevc) {
                        val t = (h shr 1) and 0x3f
                        if (t in 32..34) config = true
                        if (t in 16..21) key = true
                    } else {
                        val t = h and 0x1f
                        if (t == 7 || t == 8) config = true
                        if (t == 5) key = true
                    }
                    i += 3
                } else i++
            }
            return config to key
        }

        private val START_CODE = byteArrayOf(0, 0, 0, 1)
    }

    companion object {
        private const val TAG = "ScreenCastMirror"
        private const val MAX_QUEUE = 90
        private const val MAX_GOP_FRAMES = 900
        private const val MAX_GOP_BYTES = 48L * 1024 * 1024
    }
}
