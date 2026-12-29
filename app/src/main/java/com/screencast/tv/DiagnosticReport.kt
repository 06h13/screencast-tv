package com.screencast.tv

import android.content.Context
import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.view.Display
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Accès au rapport depuis un téléphone : adresse (encodée dans le QR code) et code court à communiquer. */
data class DiagnosticAccess(val url: String, val code: String, val summary: String)

/**
 * Rapport « Un problème ? » : état de l'appli, de la TV et du réseau, dernier plantage et derniers
 * événements anonymisés (voir [Diag]). Servi en page web par la TV pour être envoyé depuis un téléphone.
 */
object DiagnosticReport {
    /**
     * Adresse qui reçoit les rapports (bouton « Envoyer par e-mail » de la page).
     * Vide : le bouton est masqué et la page propose seulement de copier le rapport.
     */
    const val SUPPORT_EMAIL = "contact@06h13.fr"

    fun summary(context: Context, status: ScreenCastStatus): String = buildString {
        append("ScreenCast ").append(appVersion(context))
        append(" · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
        append(" · Android ").append(Build.VERSION.RELEASE)
        status.playbackError?.let { append("\n").append(it) }
    }

    fun build(context: Context, status: ScreenCastStatus, code: String, extra: Map<String, String>): String = buildString {
        appendLine("=== Rapport ScreenCast ===")
        appendLine("Code : $code")
        appendLine("Date : ${SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.FRANCE).format(Date())}")
        appendLine()
        appendLine("--- Appli et appareil ---")
        appendLine("Appli : ${appVersion(context)}")
        appendLine("Appareil : ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}, ${Build.HARDWARE})")
        appendLine("Android : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Écran : ${displayInfo(context)}")
        appendLine("Décodeurs : ${decoderInfo()}")
        appendLine("Réseau : ${networkInfo(context)}")
        appendLine("Ouverture automatique autorisée : ${if (android.provider.Settings.canDrawOverlays(context)) "oui" else "non"}")
        appendLine()
        appendLine("--- État ---")
        appendLine("DLNA : ${status.dlna}")
        appendLine("AirPlay : ${status.airPlay}")
        appendLine("Recopie : ${status.mirroring}${if (status.mirrorActive) " (active ${status.mirrorWidth}x${status.mirrorHeight})" else ""}")
        appendLine("Appareil connecté : ${status.airPlayClient?.let(Diag::sanitize) ?: "aucun"}")
        appendLine("Vidéo : ${if (status.hasMedia) (if (status.isPlaying) "en lecture" else "chargée, à l'arrêt") else "aucune"}")
        status.playbackError?.let { appendLine("Dernière erreur de lecture : $it") }
        status.detail?.let { appendLine("Détail : ${Diag.sanitize(it)}") }
        extra.forEach { (k, v) -> appendLine("$k : ${Diag.sanitize(v)}") }
        appendLine()
        appendLine("--- Dernier plantage ---")
        appendLine(Diag.lastCrash()?.trim() ?: "aucun")
        appendLine()
        appendLine("--- Derniers événements ---")
        Diag.recent(250).forEach { appendLine(it) }
    }

    /** Page web lisible sur téléphone : description, envoi par e-mail, copie du rapport. */
    fun html(context: Context, report: String, code: String): String {
        fun t(id: Int) = context.getString(id).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        /** Texte placé dans une chaîne JavaScript entre apostrophes. */
        fun js(id: Int) = context.getString(id).replace("\\", "\\\\").replace("'", "\\'")
        val escaped = report.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val mailButton = if (SUPPORT_EMAIL.isBlank()) "" else
            """<button class="primary" onclick="sendMail()">${t(R.string.web_send_email)}</button>"""
        return """<!DOCTYPE html>
<html lang="${t(R.string.web_lang)}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${t(R.string.web_title)}</title>
<style>
  body { font-family: -apple-system, system-ui, sans-serif; background:#0b1220; color:#e8eef8; margin:0; padding:20px; }
  h1 { font-size:22px; margin:0 0 4px; }
  .code { color:#9baac0; margin-bottom:18px; }
  label { display:block; font-weight:600; margin:14px 0 6px; }
  textarea { width:100%; box-sizing:border-box; border-radius:10px; border:1px solid #2b3a55; background:#121c30; color:#fff; font-size:16px; padding:10px; }
  #desc { height:110px; }
  #report { height:260px; font-family: ui-monospace, Menlo, monospace; font-size:11px; color:#b8c4d6; }
  button { width:100%; padding:14px; margin-top:10px; border:0; border-radius:12px; font-size:17px; font-weight:600; background:#1e2b44; color:#fff; }
  button.primary { background:#5cc8ff; color:#06101f; }
  .ok { color:#7be0b0; text-align:center; min-height:20px; margin-top:8px; }
  .hint { color:#9baac0; font-size:13px; margin-top:14px; }
</style></head><body>
<h1>${t(R.string.report_title)}</h1>
<div class="code">${t(R.string.web_code)} <b>$code</b></div>
<label for="desc">${t(R.string.web_what_happened)}</label>
<textarea id="desc" placeholder="${t(R.string.web_placeholder)}"></textarea>
$mailButton
<button onclick="copyReport()">${t(R.string.web_copy)}</button>
<div class="ok" id="ok"></div>
<label for="report">${t(R.string.web_technical)}</label>
<textarea id="report" readonly>$escaped</textarea>
<p class="hint">${t(R.string.web_privacy)}</p>
<script>
  function fullText() {
    var d = document.getElementById('desc').value.trim();
    return '${js(R.string.web_description)} ' + (d || '${js(R.string.web_not_given)}') + '\n\n' + document.getElementById('report').value;
  }
  function copyReport() {
    var t = document.createElement('textarea');
    t.value = fullText(); document.body.appendChild(t); t.select(); t.setSelectionRange(0, t.value.length);
    var ok = false; try { ok = document.execCommand('copy'); } catch (e) {}
    document.body.removeChild(t);
    document.getElementById('ok').textContent = ok ? '${js(R.string.web_copied)}' : '${js(R.string.web_copy_manual)}';
  }
  function sendMail() {
    var body = fullText();
    if (body.length > 6000) body = body.substring(0, 6000) + '\n${js(R.string.web_truncated)}';
    location.href = 'mailto:$SUPPORT_EMAIL?subject=' + encodeURIComponent('${js(R.string.web_subject)} [$code]') + '&body=' + encodeURIComponent(body);
  }
</script>
</body></html>"""
    }

    private fun appVersion(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val debug = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        @Suppress("DEPRECATION")
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        "${info.versionName} ($versionCode)${if (debug) " debug" else ""}"
    }.getOrDefault("?")

    private fun displayInfo(context: Context): String = runCatching {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val mode = display.mode
        val hdr = display.hdrCapabilities?.supportedHdrTypes?.isNotEmpty() == true
        "${mode.physicalWidth}x${mode.physicalHeight} @ ${"%.0f".format(mode.refreshRate)} Hz${if (hdr) ", HDR" else ""}"
    }.getOrDefault("?")

    private fun decoderInfo(): String = runCatching {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        fun describe(mime: String, label: String): String {
            val hw = codecs.filter { c -> c.supportedTypes.any { it.equals(mime, true) } && !c.name.startsWith("OMX.google.") && !c.name.startsWith("c2.android.") }
            val best = hw.firstOrNull() ?: return "$label : logiciel seulement"
            val caps = best.getCapabilitiesForType(mime).videoCapabilities
            return "$label : ${best.name} (max ${caps.supportedWidths.upper}x${caps.supportedHeights.upper})"
        }
        describe("video/avc", "H.264") + " ; " + describe("video/hevc", "HEVC")
    }.getOrDefault("?")

    private fun networkInfo(context: Context): String = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "aucun réseau actif"
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            else -> "autre"
        }
        val speed = caps.linkDownstreamBandwidthKbps.takeIf { it > 0 }?.let { ", ~${it / 1000} Mbit/s annoncés" } ?: ""
        val vpn = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) ", VPN actif" else ""
        "$type$speed$vpn"
    }.getOrDefault("?")
}
