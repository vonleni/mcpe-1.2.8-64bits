package dev.armbat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

/** The stages a guest goes through before its first frame is on screen. */
enum class LaunchStage {
    PREPARE,
    DEX,
    DEX_READ,
    DEX_REWRITE,
    DEX_WRITE,
    NATIVE,
    RESOURCES,
    SURFACE,
    ACTIVITY,
    READY,
}

private val SplashTop = Color(0xFF0A0514)
private val SplashBottom = Color(0xFF170A2E)
private val Purple = Color(0xFFA855F7)
private val PurpleLight = Color(0xFFE9D5FF)
private val PurpleDim = Color(0xFFC4B5FD)
private val Track = Color(0xFF2A1350)

/**
 * The wait between a tap and the guest's first frame.
 *
 * The client's own splash: the game's icon riding above the LENIX wordmark, a
 * slow purple pulse behind it and an indeterminate bar, so the wait reads as
 * loading rather than as a hung window. No log, no scan lines -- the line under
 * the bar is the only text and it says what the worker thread is doing.
 */
@Composable
fun LaunchScreen(app: ApkInfo?, stage: LaunchStage, modifier: Modifier = Modifier) {
    LaunchScreen(app?.label, app?.iconPath, stage, modifier)
}

/**
 * The boot screen of an archive the caller only has two facts about.
 *
 * The standalone host receives the archive path and the ends of its tile, not
 * the library entry itself: reading the library means scanning every archive on
 * disk, and the process running the guest must not do that.
 */
@Composable
fun LaunchScreen(
    label: String?,
    iconPath: String?,
    stage: LaunchStage,
    modifier: Modifier = Modifier,
) {
    // The wordmark and the icon arrive together, and the whole column settles a
    // hair larger than it started. A short entrance: the boot screen is on
    // screen for as long as the archive takes to unpack, and an arrival that
    // plays while the CPU is already busy only delays what the player is
    // waiting to read.
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        appear.animateTo(1f, tween(durationMillis = 260, easing = FastOutSlowInEasing))
    }

    // Uma animação só, a barra de progresso. Os anéis e os pontos do halo são
    // desenhados parados de propósito: cada transição infinita mantém a tela
    // inteira redesenhando a cada quadro, e o splash aparece exatamente
    // enquanto o archive é desempacotado -- quando não sobra quadro para
    // enfeite.
    val progress by rememberInfiniteTransition(label = "lenix-splash").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1500, easing = LinearEasing)),
        label = "progress",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(SplashTop, SplashBottom, SplashTop))),
        contentAlignment = Alignment.Center,
    ) {
        // The glow and its rings: the only thing moving behind the column.
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height * 0.44f)
            val halo = size.minDimension * 0.55f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Purple.copy(alpha = 0.28f), Color.Transparent),
                    center = center,
                    radius = halo,
                ),
                radius = halo,
                center = center,
            )
            for (index in 0 until 3) {
                val radius = size.minDimension * (0.18f + 0.06f * index)
                drawCircle(
                    color = Purple.copy(alpha = 0.16f - 0.04f * index),
                    radius = radius,
                    center = center,
                    style = Stroke(width = 1.2.dp.toPx()),
                )
            }
            val orbit = size.minDimension * 0.26f
            for (index in 0 until 6) {
                val radians = Math.toRadians((index * 60f).toDouble())
                drawCircle(
                    color = if (index % 2 == 0) Purple else PurpleDim,
                    radius = 2.4.dp.toPx(),
                    center = Offset(
                        center.x + cos(radians).toFloat() * orbit,
                        center.y + sin(radians).toFloat() * orbit,
                    ),
                )
            }
        }

        Column(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .padding(horizontal = 28.dp)
                .graphicsLayer {
                    alpha = appear.value
                    scaleX = 0.92f + 0.08f * appear.value
                    scaleY = 0.92f + 0.08f * appear.value
                    translationY = (1f - appear.value) * 24f
                },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xFF1C0F33))
                    .border(1.dp, Purple.copy(alpha = 0.55f), RoundedCornerShape(22.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (label != null) {
                    AppIcon(iconPath, label, Modifier.size(64.dp))
                } else {
                    Text("A", color = PurpleLight, fontSize = 34.sp, fontFamily = FontFamily.SansSerif)
                }
            }

            Spacer(Modifier.height(22.dp))
            Text(
                "LENIX",
                color = PurpleLight,
                fontSize = 34.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 8.sp,
                fontFamily = FontFamily.SansSerif,
                textAlign = TextAlign.Center,
            )
            Text(
                "CLIENT",
                color = Purple,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 7.sp,
                fontFamily = FontFamily.SansSerif,
            )

            Spacer(Modifier.height(30.dp))
            Canvas(Modifier.width(210.dp).height(5.dp)) {
                val radius = CornerRadius(size.height / 2f)
                drawRoundRect(color = Track, cornerRadius = radius, size = size)
                val chunk = size.width * 0.38f
                val left = -chunk + (size.width + chunk) * progress
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.Transparent, Purple, PurpleLight, Color.Transparent),
                        startX = left,
                        endX = left + chunk,
                    ),
                    topLeft = Offset(left, 0f),
                    size = Size(chunk, size.height),
                    cornerRadius = radius,
                )
            }

            Spacer(Modifier.height(14.dp))
            Text(
                stringResource(statusOf(stage)),
                color = PurpleDim,
                fontSize = 12.sp,
                fontFamily = FontFamily.SansSerif,
                textAlign = TextAlign.Center,
            )
            if (label != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    label,
                    color = PurpleDim.copy(alpha = 0.65f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontFamily = FontFamily.SansSerif,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

private fun statusOf(stage: LaunchStage): Int = when (stage) {
    LaunchStage.PREPARE, LaunchStage.DEX -> R.string.launch_preparing
    LaunchStage.DEX_READ -> R.string.launch_dex_read
    LaunchStage.DEX_REWRITE -> R.string.launch_dex_rewrite
    LaunchStage.DEX_WRITE -> R.string.launch_dex_write
    LaunchStage.NATIVE -> R.string.launch_native
    LaunchStage.RESOURCES -> R.string.launch_resources
    LaunchStage.SURFACE, LaunchStage.ACTIVITY, LaunchStage.READY -> R.string.launch_starting
}
