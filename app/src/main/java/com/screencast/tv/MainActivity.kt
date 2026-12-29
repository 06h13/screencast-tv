package com.screencast.tv

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.text.style.TextOverflow
import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

private val Background = Color(0xFF080D18)
private val Panel = Color(0xFF121D2E)
private val Accent = Color(0xFF63D7FF)
private val TextMuted = Color(0xFF9BAAC0)

class MainActivity : ComponentActivity() {
    private var bound = false
    private var receiverService: ScreenCastReceiverService? = null
    private var statusJob: Job? = null
    private var uiStatus by mutableStateOf(ScreenCastStatus())
    private var player by mutableStateOf<ExoPlayer?>(null)
    /** Autorisation « afficher par-dessus les autres applis » : permet d'ouvrir la recopie depuis l'arrière-plan. */
    private var overlayGranted by mutableStateOf(true)
    /** Surface de recopie actuelle ; renvoyée au service dès qu'il est connecté. */
    private var mirrorSurface: android.view.Surface? = null
    /** Incrémenté à chaque appui télécommande pendant une vidéo : fait apparaître les commandes. */
    private var controlsPing by mutableIntStateOf(0)
    /** Retour visuel de la dernière touche (« +10 s », « Pause »…). */
    private var controlsFeedback by mutableStateOf<String?>(null)
    /** Bouton sélectionné à l'écran : 0 = retour rapide, 1 = lecture/pause, 2 = avance rapide. */
    private var selectedButton by mutableIntStateOf(1)
    /** Dernier moment où les commandes ont été affichées par un appui (elles restent 4 s). */
    private var controlsShownAt = 0L
    /** Écran « Un problème ? » ouvert (adresse du rapport pour le téléphone). */
    private var diagnostic by mutableStateOf<DiagnosticAccess?>(null)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? ScreenCastReceiverService.LocalBinder)?.service() ?: return
            receiverService = service
            player = service.player()
            service.setMirrorSurface(mirrorSurface)
            statusJob?.cancel()
            statusJob = lifecycleScope.launch {
                service.status.collect {
                    // Nouvelle vidéo : sélection sur lecture/pause, commandes affichées au démarrage.
                    if (it.hasMedia && !uiStatus.hasMedia) { selectedButton = 1; controlsShownAt = System.currentTimeMillis() }
                    uiStatus = it
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            receiverService = null
            player = null
            uiStatus = ScreenCastStatus(serviceActive = false, dlna = "Reconnexion…")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diag.install(this)
        setContent {
            ScreenCastTheme {
                ScreenCastHome(
                    status = uiStatus,
                    player = player,
                    onMirrorSurface = { mirrorSurface = it; receiverService?.setMirrorSurface(it) },
                    onStopMedia = { receiverService?.stopMedia() },
                    controlsPing = controlsPing,
                    controlsFeedback = controlsFeedback,
                    onMediaAction = { mediaAction(it) },
                    selectedButton = selectedButton,
                    showOverlayHint = !overlayGranted,
                    onRequestOverlay = { requestOverlayPermission() },
                    diagnostic = diagnostic,
                    onReportProblem = { openDiagnostic() },
                    onCloseDiagnostic = { receiverService?.closeDiagnostic(); diagnostic = null }
                )
            }
        }

        val serviceIntent = Intent(this, ScreenCastReceiverService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        bound = bindService(serviceIntent, connection, BIND_AUTO_CREATE)
    }

    /** Télécommande pendant une vidéo : pause, avance, retour (voir ScreenCastReceiverService.handleRemoteKey). */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && uiStatus.hasMedia) {
            val live = player?.isCurrentMediaItemLive == true
            val controlsVisible = player?.isPlaying != true || System.currentTimeMillis() - controlsShownAt < CONTROLS_TIMEOUT_MS
            when (event.keyCode) {
                // Flèches : déplacer la sélection entre les boutons (premier appui : juste afficher les commandes).
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (controlsVisible && !live) {
                        val delta = if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                        selectedButton = (selectedButton + delta).coerceIn(0, 2)
                    }
                    showControls(null)
                    return true
                }
                // OK : activer le bouton sélectionné (premier appui : juste afficher les commandes).
                android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER,
                android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (!controlsVisible) { showControls(null); return true }
                    val key = when (if (live) 1 else selectedButton) {
                        0 -> android.view.KeyEvent.KEYCODE_MEDIA_REWIND
                        2 -> android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                        else -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    }
                    mediaAction(key)
                    return true
                }
            }
            if (mediaAction(event.keyCode)) return true
            // ↑ ↓ (ou toute autre touche de navigation) : simplement afficher les commandes.
            if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP || event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN ||
                event.keyCode == android.view.KeyEvent.KEYCODE_MENU || event.keyCode == android.view.KeyEvent.KEYCODE_INFO) {
                showControls(null)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Exécute une commande de lecture (touche télécommande ou bouton à l'écran) et affiche le retour visuel. */
    private fun mediaAction(keyCode: Int): Boolean {
        val wasPlaying = player?.isPlaying == true
        val feedback = when (keyCode) {
            android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> FEEDBACK_FORWARD
            android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> FEEDBACK_REWIND
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_SPACE ->
                if (wasPlaying) FEEDBACK_PAUSE else FEEDBACK_PLAY
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> FEEDBACK_PLAY
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> FEEDBACK_PAUSE
            else -> null
        }
        if (receiverService?.handleRemoteKey(keyCode) != true) return false
        showControls(feedback)
        return true
    }

    private fun showControls(feedback: String?) {
        controlsFeedback = feedback
        controlsShownAt = System.currentTimeMillis()
        controlsPing++
    }

    private fun openDiagnostic() {
        if (diagnostic != null) return
        val service = receiverService
        diagnostic = service?.openDiagnostic()
            ?: DiagnosticAccess("", "", DiagnosticReport.summary(this, uiStatus)) // service indisponible : résumé seul
    }

    override fun onResume() {
        super.onResume()
        overlayGranted = android.provider.Settings.canDrawOverlays(this)
    }

    private fun requestOverlayPermission() {
        val withPackage = Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName"))
        val generic = Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
        val opened = runCatching { startActivity(withPackage) }.isSuccess || runCatching { startActivity(generic) }.isSuccess
        if (!opened) {
            android.widget.Toast.makeText(
                this,
                getString(R.string.overlay_unavailable),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        receiverService?.setMirrorSurface(null)
        statusJob?.cancel()
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        // The receiver service intentionally remains alive when the home Activity is closed.
        super.onDestroy()
    }
}

@Composable
private fun ScreenCastTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Background,
            background = Background,
            surface = Panel,
            onSurface = Color.White,
            secondary = Color(0xFF9AABFF)
        ),
        content = content
    )
}

@Composable
private fun ScreenCastHome(
    status: ScreenCastStatus,
    player: ExoPlayer?,
    onMirrorSurface: (android.view.Surface?) -> Unit,
    onStopMedia: () -> Unit,
    controlsPing: Int,
    controlsFeedback: String?,
    onMediaAction: (Int) -> Unit,
    selectedButton: Int,
    showOverlayHint: Boolean,
    onRequestOverlay: () -> Unit,
    diagnostic: DiagnosticAccess?,
    onReportProblem: () -> Unit,
    onCloseDiagnostic: () -> Unit
) {
    val showMedia = status.hasMedia && player != null
    Box(Modifier.fillMaxSize()) {
        // Surface de recopie toujours prête (cachée derrière le tableau de bord) : le décodeur peut
        // démarrer dès la première image, sans attendre que l'interface construise l'écran de recopie.
        // Elle est retirée pendant une vidéo pour ne pas entrer en conflit avec la surface du lecteur.
        if (!showMedia) MirrorFullscreen(status, onMirrorSurface)
        if (!status.mirrorActive && !showMedia) ScreenCastDashboard(status, showOverlayHint, onRequestOverlay, onReportProblem)
        // Une vidéo AirPlay/DLNA passe devant la recopie (YouTube sur iPhone bascule en mode vidéo AirPlay).
        if (showMedia) {
            MediaFullscreen(player!!, onStopMedia)
            PlayerControls(player, status.mediaTitle, controlsPing, controlsFeedback, selectedButton, onMediaAction)
        }
        status.pinCode?.let { PinOverlay(it) }
        diagnostic?.let { DiagnosticOverlay(it, status.diagnosticViewed, onCloseDiagnostic) }
    }
}

/** « Un problème ? » : QR code vers le rapport, à ouvrir sur un téléphone connecté au même Wi-Fi. */
@Composable
private fun DiagnosticOverlay(access: DiagnosticAccess, viewed: Boolean, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val qr = remember(access.url) { access.url.takeIf { it.isNotEmpty() }?.let { qrBitmap(it, 480) } }
    Box(Modifier.fillMaxSize().background(Color(0xF2070C16)), contentAlignment = Alignment.Center) {
        Row(
            Modifier.clip(RoundedCornerShape(28.dp)).background(Panel).padding(40.dp),
            horizontalArrangement = Arrangement.spacedBy(44.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (qr != null) {
                Box(Modifier.size(260.dp).clip(RoundedCornerShape(16.dp)).background(Color.White).padding(12.dp)) {
                    Image(qr, contentDescription = stringResource(R.string.report_qr_description), filterQuality = FilterQuality.None, modifier = Modifier.fillMaxSize())
                }
            }
            Column(Modifier.width(440.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.report_title), color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                if (qr != null) {
                    Text(
                        stringResource(R.string.report_scan_hint),
                        color = TextMuted, fontSize = 16.sp, lineHeight = 22.sp
                    )
                    Text(stringResource(R.string.report_code, access.code), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    if (viewed) Text(stringResource(R.string.report_opened), color = Color(0xFF7BE0B0), fontSize = 16.sp)
                    Text(access.url.substringBefore("?"), color = TextMuted.copy(alpha = 0.7f), fontSize = 12.sp)
                } else {
                    Text(stringResource(R.string.report_no_service),
                        color = TextMuted, fontSize = 16.sp, lineHeight = 22.sp)
                }
                Text(access.summary, color = TextMuted.copy(alpha = 0.8f), fontSize = 12.sp, lineHeight = 17.sp)
                Text(stringResource(R.string.report_back_to_close), color = TextMuted.copy(alpha = 0.6f), fontSize = 12.sp)
            }
        }
    }
}

private fun qrBitmap(text: String, size: Int): ImageBitmap {
    val hints = mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val pixels = IntArray(size * size) { i -> if (matrix[i % size, i / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    return android.graphics.Bitmap.createBitmap(pixels, size, size, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Bouton discret, lisible à la télécommande : cadre bleu quand il est sélectionné. */
@Composable
private fun TvTextButton(text: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .clip(RoundedCornerShape(20.dp))
            .border(1.dp, if (focused) Accent else Color.Transparent, RoundedCornerShape(20.dp))
            .background(if (focused) Accent.copy(alpha = 0.15f) else Color.Transparent)
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(text, color = if (focused) Color.White else TextMuted, fontSize = 13.sp)
    }
}

/** Recopie AirPlay : surface plein écran, au format de l'appareil source. */
@Composable
private fun MirrorFullscreen(status: ScreenCastStatus, onMirrorSurface: (android.view.Surface?) -> Unit) {
    val ratio = if (status.mirrorWidth > 0 && status.mirrorHeight > 0)
        status.mirrorWidth.toFloat() / status.mirrorHeight.toFloat() else 16f / 9f
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { context ->
                SurfaceView(context).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) = onMirrorSurface(holder.surface)
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                        override fun surfaceDestroyed(holder: SurfaceHolder) = onMirrorSurface(null)
                    })
                }
            },
            update = { it.keepScreenOn = status.mirrorActive },
            // Le plus grand rectangle au format de la source qui tient dans l'écran (bandes noires minimales).
            modifier = Modifier.aspectRatio(ratio)
        )
    }
}

/** Vidéo DLNA ou AirPlay en plein écran ; la touche Retour arrête la lecture. */
@Composable
private fun MediaFullscreen(player: ExoPlayer, onStopMedia: () -> Unit) {
    BackHandler { onStopMedia() }
    AndroidView(
        factory = { context -> PlayerView(context).apply { this.player = player; useController = false; keepScreenOn = true } },
        update = { it.player = player },
        modifier = Modifier.fillMaxSize().background(Color.Black)
    )
}

/** Instantané de l'état du lecteur, relu régulièrement (ExoPlayer n'est pas observable directement par Compose). */
private data class PlaybackSnapshot(
    val positionMs: Long = 0L,
    val durationMs: Long = C.TIME_UNSET,
    val bufferedMs: Long = 0L,
    val isPlaying: Boolean = false,
    val buffering: Boolean = false,
    val ended: Boolean = false,
    val live: Boolean = false
)

/**
 * Commandes de lecture par-dessus la vidéo : titre, barre de progression, temps, aide télécommande.
 * Apparaissent à chaque appui, à la pause ou au chargement ; disparaissent après 4 s de lecture.
 */
@Composable
private fun PlayerControls(player: ExoPlayer, title: String?, ping: Int, feedback: String?, selected: Int, onAction: (Int) -> Unit) {
    var snap by remember { mutableStateOf(PlaybackSnapshot()) }
    LaunchedEffect(player) {
        while (true) {
            snap = PlaybackSnapshot(
                positionMs = player.currentPosition.coerceAtLeast(0L),
                durationMs = player.duration,
                bufferedMs = player.bufferedPosition.coerceAtLeast(0L),
                isPlaying = player.isPlaying,
                buffering = player.playbackState == Player.STATE_BUFFERING,
                ended = player.playbackState == Player.STATE_ENDED,
                live = player.isCurrentMediaItemLive
            )
            delay(250)
        }
    }

    // Dernier moment où les commandes ont été demandées (appui, changement lecture/pause).
    var shownAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(ping, snap.isPlaying) { shownAt = System.currentTimeMillis(); visible = true }
    LaunchedEffect(shownAt, snap.isPlaying, snap.buffering) {
        if (snap.isPlaying && !snap.buffering) { delay(CONTROLS_TIMEOUT_MS); visible = false }
    }
    // Bulle de retour (« +10 s ») au centre, brièvement.
    var bubble by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(ping) { bubble = feedback; if (feedback != null) { delay(900); bubble = null } }

    val show = visible || !snap.isPlaying || snap.buffering
    Box(Modifier.fillMaxSize()) {
        if (snap.buffering) {
            CircularProgressIndicator(color = Accent, strokeWidth = 4.dp, modifier = Modifier.align(Alignment.Center).size(64.dp))
        } else {
            AnimatedVisibility(visible = bubble != null, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.Center)) {
                Box(
                    Modifier.size(112.dp).clip(RoundedCornerShape(56.dp)).background(Color(0xAA000000)),
                    contentAlignment = Alignment.Center
                ) {
                    when (val b = bubble) {
                        FEEDBACK_PLAY, FEEDBACK_PAUSE -> MediaIcon(b, Modifier.size(44.dp))
                        FEEDBACK_FORWARD, FEEDBACK_REWIND -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            MediaIcon(b, Modifier.size(width = 48.dp, height = 30.dp))
                            Text(stringResource(R.string.seek_step), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                        else -> Unit
                    }
                }
            }
        }

        AnimatedVisibility(visible = show, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                // Haut : titre
                Box(
                    Modifier.fillMaxWidth().align(Alignment.TopStart)
                        .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                        .padding(start = 56.dp, end = 56.dp, top = 32.dp, bottom = 48.dp)
                ) {
                    Text(
                        title ?: stringResource(R.string.video_default_title), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                // Bas : barre de progression et temps, puis boutons retour / lecture-pause / avance
                Column(
                    Modifier.fillMaxWidth().align(Alignment.BottomStart)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                        .padding(start = 56.dp, end = 56.dp, top = 64.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    val live = snap.live
                    val durationKnown = snap.durationMs != C.TIME_UNSET && snap.durationMs > 0L
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (live) {
                            Text(stringResource(R.string.live), color = Color(0xFFFF5A5A), fontSize = 14.sp, fontWeight = FontWeight.Black)
                            Spacer(Modifier.weight(1f))
                        } else {
                            Text(formatTime(snap.positionMs), color = Color.White, fontSize = 16.sp, modifier = Modifier.width(84.dp))
                            if (durationKnown) ProgressBar(snap.positionMs, snap.bufferedMs, snap.durationMs, Modifier.weight(1f))
                            else Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x33FFFFFF)))
                            Text(
                                formatTime(snap.durationMs), color = TextMuted, fontSize = 16.sp,
                                modifier = Modifier.padding(start = 16.dp).width(84.dp)
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val lit = bubble
                        if (!live) ControlButton(FEEDBACK_REWIND, lit == FEEDBACK_REWIND, selected == 0, 52.dp) {
                            onAction(android.view.KeyEvent.KEYCODE_MEDIA_REWIND)
                        }
                        ControlButton(
                            if (snap.isPlaying) FEEDBACK_PAUSE else FEEDBACK_PLAY,
                            lit == FEEDBACK_PLAY || lit == FEEDBACK_PAUSE, live || selected == 1, 64.dp
                        ) { onAction(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }
                        if (!live) ControlButton(FEEDBACK_FORWARD, lit == FEEDBACK_FORWARD, selected == 2, 52.dp) {
                            onAction(android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
                        }
                    }
                }
            }
        }
    }
}

internal const val CONTROLS_TIMEOUT_MS = 4000L
internal const val FEEDBACK_PLAY = "play"
internal const val FEEDBACK_PAUSE = "pause"
internal const val FEEDBACK_FORWARD = "forward"
internal const val FEEDBACK_REWIND = "rewind"

/** Symboles dessinés (pas de caractère spécial : certaines TV les affichent en emoji ou en carré vide). */
@Composable
private fun MediaIcon(kind: String, modifier: Modifier, color: Color = Color.White) {
    Canvas(modifier) {
        val w = size.width; val h = size.height
        fun triangle(x0: Float, x1: Float) = Path().apply { moveTo(x0, 0f); lineTo(x1, h / 2f); lineTo(x0, h); close() }
        when (kind) {
            FEEDBACK_PAUSE -> {
                drawRect(color, Offset(w * 0.14f, 0f), Size(w * 0.26f, h))
                drawRect(color, Offset(w * 0.60f, 0f), Size(w * 0.26f, h))
            }
            FEEDBACK_PLAY -> drawPath(triangle(w * 0.18f, w * 0.95f), color)
            FEEDBACK_FORWARD -> { drawPath(triangle(0f, w / 2f), color); drawPath(triangle(w / 2f, w), color) }
            FEEDBACK_REWIND -> { drawPath(triangle(w / 2f, 0f), color); drawPath(triangle(w, w / 2f), color) }
        }
    }
}

/** Bouton rond de la barre de lecture ; s'allume brièvement quand la touche correspondante est pressée. */
@Composable
private fun ControlButton(kind: String, lit: Boolean, focused: Boolean, diameter: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val iconW = if (kind == FEEDBACK_FORWARD || kind == FEEDBACK_REWIND) diameter * 0.46f else diameter * 0.36f
    val iconH = if (kind == FEEDBACK_FORWARD || kind == FEEDBACK_REWIND) diameter * 0.30f else diameter * 0.36f
    // Bouton sélectionné : plus grand, fond blanc ; bouton actionné : bleu.
    val size = if (focused) diameter * 1.15f else diameter
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size / 2))
            .background(when { lit -> Accent; focused -> Color.White; else -> Color(0x33FFFFFF) })
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        MediaIcon(kind, Modifier.size(width = iconW, height = iconH), if (lit || focused) Background else Color.White)
    }
}

@Composable
private fun ProgressBar(positionMs: Long, bufferedMs: Long, durationMs: Long, modifier: Modifier) {
    val played = (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
    val buffered = (bufferedMs.toFloat() / durationMs).coerceIn(played, 1f)
    Box(modifier.height(18.dp), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x33FFFFFF)))
        if (buffered > 0f) Box(Modifier.fillMaxWidth(buffered).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x55FFFFFF)))
        if (played > 0f) Box(Modifier.fillMaxWidth(played).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Accent))
        // Curseur : une boîte de la largeur jouée, alignée à droite, porte la pastille.
        Box(Modifier.fillMaxWidth(played.coerceAtLeast(0.001f)), contentAlignment = Alignment.CenterEnd) {
            Box(Modifier.size(16.dp).clip(RoundedCornerShape(8.dp)).background(Color.White))
        }
    }
}

private fun formatTime(ms: Long): String {
    if (ms == C.TIME_UNSET || ms < 0) return "--:--"
    val total = ms / 1000
    val h = total / 3600; val m = (total % 3600) / 60; val sec = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

@Composable
private fun PinOverlay(code: String) {
    Box(Modifier.fillMaxSize().background(Color(0xCC000000)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.clip(RoundedCornerShape(24.dp)).background(Panel).padding(horizontal = 48.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(stringResource(R.string.pin_title), color = TextMuted, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(code, color = Color.White, fontSize = 56.sp, fontWeight = FontWeight.Black, letterSpacing = 8.sp)
            Text(stringResource(R.string.pin_hint), color = TextMuted, fontSize = 13.sp)
        }
    }
}

/**
 * Écran d'accueil minimal : le nom à choisir sur le téléphone, l'état du récepteur
 * et une seule consigne. Tout le reste est automatique.
 */
@Composable
private fun ScreenCastDashboard(status: ScreenCastStatus, showOverlayHint: Boolean, onRequestOverlay: () -> Unit, onReportProblem: () -> Unit) {
    val error = listOf(status.dlna, status.airPlay).any { it.contains("Erreur") }
    // Prêt dès qu'un récepteur tourne : DLNA visible sur le réseau ou moteur AirPlay initialisé.
    val ready = status.serviceActive && !error && (
        status.dlna.startsWith("Disponible") || status.dlna.contains("actif") || status.airPlay.startsWith("Initialisé")
    )
    val (dotColor, stateText) = when {
        error -> Color(0xFFFF8A80) to stringResource(R.string.state_error)
        status.airPlayClient != null -> Color(0xFF7BE0B0) to stringResource(R.string.state_connected, status.airPlayClient)
        ready -> Color(0xFF7BE0B0) to stringResource(R.string.state_ready)
        else -> Color(0xFFFFCF85) to stringResource(R.string.state_starting)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF101A2B), Background))),
        contentAlignment = Alignment.Center
    ) {
        // Une seule colonne : le contenu au centre, le bouton « Un problème ? » et le nom en bas.
        // Les espaces flexibles évitent tout chevauchement, même sur un petit écran.
        Column(
            Modifier.fillMaxSize().padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(50)).background(dotColor))
                Spacer(Modifier.width(10.dp))
                Text(stateText, color = TextMuted, fontSize = 16.sp)
            }
            Spacer(Modifier.height(18.dp))
            Text("TV", color = Color.White, fontSize = 120.sp, fontWeight = FontWeight.Bold, lineHeight = 120.sp)
            Spacer(Modifier.height(18.dp))
            Text(stringResource(R.string.home_instruction), color = Color.White, fontSize = 20.sp)
            status.playbackError?.let {
                Spacer(Modifier.height(20.dp))
                Text(it, color = Color(0xFFFF8A80), fontSize = 15.sp)
            }

            if (showOverlayHint) {
                Spacer(Modifier.height(36.dp))
                OutlinedButton(onClick = onRequestOverlay, border = BorderStroke(1.dp, Accent.copy(alpha = 0.6f))) {
                    Text(stringResource(R.string.allow_auto_open), color = Accent, fontSize = 14.sp)
                }
            }
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.height(16.dp))
            TvTextButton(stringResource(R.string.report_problem_button), onReportProblem)
            Spacer(Modifier.height(8.dp))
            Text(
                "ScreenCast",
                color = TextMuted.copy(alpha = 0.6f), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp
            )
        }
    }
}
