package com.screencast.tv

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Journal de diagnostic de l'appli, utilisé par « Un problème ? ».
 *
 * - Garde en mémoire les derniers événements (démarrage, connexions, lectures, erreurs), même en version
 *   publiée où les journaux Android de niveau info sont supprimés à la compilation.
 * - Anonymise ce qu'il enregistre : une adresse de vidéo devient « https://site.com/…/.m3u8 » et
 *   une adresse IP « 192.168.1.* ». Aucun titre, mot de passe ni identifiant n'est gardé.
 * - Enregistre le dernier plantage dans un fichier, pour qu'il figure dans le rapport suivant.
 */
object Diag {
    private const val MAX_EVENTS = 400
    private val events = ArrayDeque<String>()
    private val time = SimpleDateFormat("dd/MM HH:mm:ss.SSS", Locale.FRANCE)
    @Volatile private var crashFile: File? = null

    /** À appeler au démarrage (service et écran) ; sans effet après le premier appel. */
    fun install(context: Context) {
        if (crashFile != null) return
        synchronized(this) {
            if (crashFile != null) return
            crashFile = File(context.applicationContext.filesDir, "last_crash.txt")
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                runCatching {
                    val text = buildString {
                        appendLine("${time.format(Date())} — fil « ${thread.name} »")
                        appendLine(sanitize(Log.getStackTraceString(error)).lines().take(40).joinToString("\n"))
                        appendLine("— Derniers événements avant le plantage —")
                        recent(60).forEach { appendLine(it) }
                    }
                    crashFile?.writeText(text)
                }
                previous?.uncaughtException(thread, error)
            }
        }
    }

    fun v(tag: String, msg: String, tr: Throwable? = null): Int { record('V', tag, msg, tr); Log.v(tag, msg, tr); return 0 }
    fun d(tag: String, msg: String, tr: Throwable? = null): Int { record('D', tag, msg, tr); Log.d(tag, msg, tr); return 0 }
    fun i(tag: String, msg: String, tr: Throwable? = null): Int { record('I', tag, msg, tr); Log.i(tag, msg, tr); return 0 }
    fun w(tag: String, msg: String, tr: Throwable? = null): Int { record('W', tag, msg, tr); Log.w(tag, msg, tr); return 0 }
    fun w(tag: String, tr: Throwable): Int { record('W', tag, "", tr); Log.w(tag, tr); return 0 }
    fun e(tag: String, msg: String, tr: Throwable? = null): Int { record('E', tag, msg, tr); Log.e(tag, msg, tr); return 0 }

    /** Les [count] derniers événements, du plus ancien au plus récent. */
    fun recent(count: Int = MAX_EVENTS): List<String> = synchronized(events) { events.toList().takeLast(count) }

    fun lastCrash(): String? = crashFile?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() }

    fun clearCrash() { crashFile?.delete() }

    private fun record(level: Char, tag: String, msg: String, tr: Throwable?) {
        val line = buildString {
            append(time.format(Date())).append(' ').append(level).append(' ').append(tag.removePrefix("ScreenCast")).append(": ")
            append(sanitize(msg))
            if (tr != null) {
                append(" | ").append(tr.javaClass.simpleName)
                tr.message?.let { append(": ").append(sanitize(it).take(300)) }
                if (level == 'E') tr.stackTrace.take(6).forEach { append("\n      at ").append(it) }
            }
        }
        synchronized(events) {
            events.addLast(line)
            while (events.size > MAX_EVENTS) events.removeFirst()
        }
    }

    private val urlRegex = Regex("""\b(https?|rtsp|rtmp)://([^/\s"'<>?#]+)([^\s"'<>]*)""", RegexOption.IGNORE_CASE)
    private val ipv4Regex = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")

    /** Retire les données personnelles : adresses complètes des vidéos et dernier octet des IP. */
    fun sanitize(text: String): String {
        val noUrls = urlRegex.replace(text) { m ->
            val path = m.groupValues[3].substringBefore('?').substringBefore('#')
            val ext = path.substringAfterLast('/').substringAfterLast('.', "").take(5)
            "${m.groupValues[1]}://${m.groupValues[2]}/…" + (if (ext.isNotEmpty() && ext.all(Char::isLetterOrDigit)) ".$ext" else "")
        }
        return ipv4Regex.replace(noUrls) { m -> "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3]}.*" }
    }
}
