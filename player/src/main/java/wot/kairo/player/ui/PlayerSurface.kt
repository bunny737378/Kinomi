package wot.kairo.player.ui

import android.graphics.Color as AndroidColor
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import wot.kairo.player.R
import wot.kairo.player.model.PlayerResizeMode
import wot.kairo.player.model.PlayerSubtitleCue
import wot.kairo.player.model.PlayerSubtitleStyle

@OptIn(UnstableApi::class)
@Composable
internal fun PlayerSurface(
    exoPlayer: ExoPlayer,
    resizeMode: PlayerResizeMode,
    subtitleStyle: PlayerSubtitleStyle,
    isFullscreen: Boolean = false,
    subtitlesEnabled: Boolean,
    selectedSubtitleTrackId: String?,
    subtitleDelayMs: Long,
    currentPositionMs: Long,
    subtitleCues: List<PlayerSubtitleCue>,
    media3SubtitleText: String,
    isPlaying: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val media3Resize = when (resizeMode) {
        PlayerResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        PlayerResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        PlayerResizeMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    }

    val subFontFamily = remember(subtitleStyle.bold) {
        val assetPath = if (subtitleStyle.bold) "Bold.otf" else "SemiBold.otf"
        val tf = runCatching {
            Typeface.createFromAsset(context.assets, assetPath)
        }.getOrNull() ?: if (subtitleStyle.bold) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF
        FontFamily(tf)
    }

    val activeFontSizeSp = if (isFullscreen) {
        subtitleStyle.landscapeFontSizeSp
    } else {
        subtitleStyle.portraitFontSizeSp
    }.coerceIn(10f, 36f)

    val horizontalBias = if (isFullscreen) {
        subtitleStyle.landscapeHorizontalBias
    } else {
        subtitleStyle.portraitHorizontalBias
    }.coerceIn(-1f, 1f)

    val verticalBias = if (isFullscreen) {
        subtitleStyle.landscapeVerticalBias
    } else {
        subtitleStyle.portraitVerticalBias
    }.coerceIn(-1f, 1f)

    val rawBgRgb = subtitleStyle.backgroundColorArgb.toInt() and 0x00FFFFFF
    val textArgb = subtitleStyle.textColorArgb.toInt()

    val displaySubText = remember(
        subtitlesEnabled,
        selectedSubtitleTrackId,
        media3SubtitleText,
        subtitleDelayMs,
        currentPositionMs,
        subtitleCues
    ) {
        if (!subtitlesEnabled || selectedSubtitleTrackId == null) {
            ""
        } else if (subtitleDelayMs != 0L && subtitleCues.isNotEmpty()) {
            val lookupMs = (currentPositionMs - subtitleDelayMs).coerceAtLeast(0L)
            subtitleCues
                .filter { lookupMs in it.startMs..it.endMs }
                .joinToString("\n") { it.text }
        } else {
            media3SubtitleText
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                val view = LayoutInflater.from(ctx).inflate(
                    R.layout.xtream_player_view,
                    null,
                    false
                ) as PlayerView
                view.apply {
                    useController = false
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setShutterBackgroundColor(AndroidColor.BLACK)
                    subtitleView?.visibility = View.GONE
                    clipChildren = true
                    clipToPadding = true
                    clipToOutline = true
                    findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)?.let { frame ->
                        if (frame is android.view.ViewGroup) {
                            frame.clipChildren = true
                            frame.clipToPadding = true
                        }
                        frame.clipToOutline = true
                    }
                    player = exoPlayer
                }
            },
            update = { view ->
                if (view.player !== exoPlayer) {
                    view.player = exoPlayer
                }
                if (view.resizeMode != media3Resize) {
                    view.resizeMode = media3Resize
                }
                view.subtitleView?.visibility = View.GONE
                view.clipToOutline = true
                view.clipChildren = true
                view.keepScreenOn = isPlaying
            },
            onRelease = { view ->
                view.keepScreenOn = false
                view.player = null
            },
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
        )

        if (displaySubText.isNotBlank()) {
            val composeBg = Color(rawBgRgb).copy(alpha = subtitleStyle.backgroundAlpha.coerceIn(0f, 0.90f))
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .align(BiasAlignment(horizontalBias = horizontalBias, verticalBias = verticalBias))
                        .then(
                            if (subtitleStyle.backgroundAlpha > 0.02f) {
                                Modifier
                                    .background(composeBg, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 12.dp, vertical = 5.dp)
                            } else Modifier
                        )
                ) {
                    Text(
                        text = displaySubText,
                        style = TextStyle(
                            color = Color(textArgb),
                            fontSize = activeFontSizeSp.sp,
                            fontFamily = subFontFamily,
                            fontWeight = if (subtitleStyle.bold) FontWeight.Bold else FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            lineHeight = (activeFontSizeSp * 1.28f).sp,
                            shadow = if (subtitleStyle.edgeShadow) {
                                Shadow(
                                    color = Color.Black.copy(alpha = 0.92f),
                                    blurRadius = 6f
                                )
                            } else null
                        )
                    )
                }
            }
        }
    }
}
