package com.screencast.tv

import android.util.Log
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Événements UPnP (GENA) : les contrôleurs (Windows « Caster sur l'appareil », BubbleUPnP…)
 * s'abonnent aux services et sont prévenus des changements (lecture, pause, volume…).
 *
 * - SUBSCRIBE (nouvel abonnement ou renouvellement), UNSUBSCRIBE ;
 * - NOTIFY envoyé à chaque abonné, avec un numéro de séquence (SEQ) croissant ;
 * - un premier événement complet est envoyé juste après l'abonnement (exigé par la norme).
 */
class GenaEvents(private val executor: ExecutorService) {
    private class Subscription(
        val sid: String,
        val service: String,
        val callbacks: List<String>,
        @Volatile var expiresAt: Long,
        var seq: Long = 0
    )

    private val subscriptions = ConcurrentHashMap<String, Subscription>()

    /** Un seul fil d'envoi : les NOTIFY partent dans l'ordre de leurs numéros SEQ (le pool partagé les mélangeait). */
    private val sender: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "gena-notify").apply { isDaemon = true } }

    /** Résultat d'un SUBSCRIBE : SID et durée accordée, ou null si la requête est invalide (412). */
    fun subscribe(service: String, callbackHeader: String?, sidHeader: String?, timeoutHeader: String?): Pair<String, Int>? {
        val timeout = parseTimeout(timeoutHeader)
        val now = System.currentTimeMillis()
        if (!sidHeader.isNullOrBlank()) {
            val existing = subscriptions[sidHeader.trim()] ?: return null
            existing.expiresAt = now + timeout * 1000L
            return existing.sid to timeout
        }
        val callbacks = Regex("<([^>]+)>").findAll(callbackHeader ?: "").map { it.groupValues[1].trim() }
            .filter { it.startsWith("http://", ignoreCase = true) }.toList()
        if (callbacks.isEmpty()) return null
        val sid = "uuid:" + UUID.randomUUID()
        subscriptions[sid] = Subscription(sid, service, callbacks, now + timeout * 1000L)
        Diag.i(TAG, "GENA subscribe $service → ${callbacks.first()} ($sid)")
        return sid to timeout
    }

    fun unsubscribe(sid: String?): Boolean = sid != null && subscriptions.remove(sid.trim()) != null

    /** Envoie un événement à un abonné précis (événement initial). */
    fun notifyOne(sid: String, propertySet: String) {
        val sub = subscriptions[sid] ?: return
        sender.execute { send(sub, propertySet) }
    }

    /** Envoie un événement à tous les abonnés d'un service. */
    fun notifyAll(service: String, propertySet: String) {
        val now = System.currentTimeMillis()
        subscriptions.values.toList().forEach { sub ->
            if (sub.expiresAt < now) { subscriptions.remove(sub.sid); return@forEach }
            if (sub.service == service) sender.execute { send(sub, propertySet) }
        }
    }

    fun clear() = subscriptions.clear()

    fun count(): Int = subscriptions.size

    private fun send(sub: Subscription, body: String) {
        val seq: Long
        synchronized(sub) { seq = sub.seq; sub.seq = if (sub.seq == 4_294_967_295L) 1 else sub.seq + 1 }
        val bytes = body.toByteArray(Charsets.UTF_8)
        for (callback in sub.callbacks) {
            try {
                val uri = URI(callback)
                val host = uri.host ?: continue
                val port = if (uri.port > 0) uri.port else 80
                val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 3000)
                    socket.soTimeout = 3000
                    val header = "NOTIFY $path HTTP/1.1\r\n" +
                        "HOST: $host:$port\r\n" +
                        "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n" +
                        "NT: upnp:event\r\n" +
                        "NTS: upnp:propchange\r\n" +
                        "SID: ${sub.sid}\r\n" +
                        "SEQ: $seq\r\n" +
                        "CONTENT-LENGTH: ${bytes.size}\r\n" +
                        "CONNECTION: close\r\n\r\n"
                    val out = socket.getOutputStream()
                    out.write(header.toByteArray(Charsets.US_ASCII)); out.write(bytes); out.flush()
                    // Lire la ligne de statut pour ne pas couper la connexion trop tôt.
                    runCatching { BufferedInputStream(socket.getInputStream()).read(ByteArray(64)) }
                }
                return // un seul callback qui répond suffit
            } catch (e: Exception) {
                Diag.w(TAG, "GENA notify failed: ${e.message}")
            }
        }
    }

    private fun parseTimeout(header: String?): Int {
        val value = header?.trim()?.lowercase() ?: return DEFAULT_TIMEOUT
        if (value.contains("infinite")) return DEFAULT_TIMEOUT
        return value.substringAfter("second-", "").toIntOrNull()?.coerceIn(60, 7200) ?: DEFAULT_TIMEOUT
    }

    companion object {
        private const val TAG = "ScreenCastGENA"
        private const val DEFAULT_TIMEOUT = 1800

        fun attr(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        private fun text(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /** Enveloppe un événement « LastChange » (AVTransport / RenderingControl). */
        fun lastChange(eventXml: String) =
            """<?xml version="1.0" encoding="utf-8"?><e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0"><e:property><LastChange>${text(eventXml)}</LastChange></e:property></e:propertyset>"""

        /** Enveloppe des variables d'état simples (ConnectionManager). */
        fun properties(values: Map<String, String>) =
            """<?xml version="1.0" encoding="utf-8"?><e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">""" +
                values.entries.joinToString("") { (k, v) -> "<e:property><$k>${text(v)}</$k></e:property>" } +
                "</e:propertyset>"
    }
}
