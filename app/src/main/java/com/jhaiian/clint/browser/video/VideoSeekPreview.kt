package com.jhaiian.clint.browser.video

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jhaiian.clint.mediacapture.formatMediaPreviewClock
import kotlin.math.roundToInt

@Composable
internal fun VideoSeekPreviewCard(
    visible: Boolean,
    timeMs: Long,
    anchorCenterXPx: Float,
    containerWidthPx: Int,
    preview: VideoThumbnailPreviewState,
    modifier: Modifier = Modifier
) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val ratio = preview.aspectRatio.coerceIn(0.65f, 2.39f)
    val maxWidthDp = if (screenWidthDp >= 520) 172f else 148f
    val maxHeightDp = 112f
    val rawHeightDp = maxWidthDp / ratio
    val cardHeightDp = rawHeightDp.coerceAtMost(maxHeightDp)
    val cardWidthDp = (cardHeightDp * ratio).coerceAtMost(maxWidthDp)
    val showFrameBox = preview.frame != null || preview.loading

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(80)) + scaleIn(
            initialScale = 0.92f,
            transformOrigin = TransformOrigin(0.5f, 1f),
            animationSpec = tween(100)
        ),
        exit = fadeOut(tween(110)) + scaleOut(
            targetScale = 0.95f,
            transformOrigin = TransformOrigin(0.5f, 1f),
            animationSpec = tween(110)
        ),
        modifier = modifier.graphicsLayer {
            val width = size.width
            val maxX = (containerWidthPx - width).coerceAtLeast(0f)
            translationX = (anchorCenterXPx - width / 2f).coerceIn(0f, maxX)
        }
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (showFrameBox) {
                val shape = RoundedCornerShape(10.dp)
                Box(
                    modifier = Modifier
                        .size(width = cardWidthDp.dp, height = cardHeightDp.dp)
                        .shadow(10.dp, shape, clip = false)
                        .clip(shape)
                        .background(Color.Black)
                        .border(1.5.dp, Color.White.copy(alpha = 0.9f), shape)
                ) {
                    val frame = preview.frame
                    if (frame != null) {
                        ThumbnailFrameCanvas(frame, Modifier.fillMaxSize())
                    } else {
                        ThumbnailShimmerPlaceholder(Modifier.fillMaxSize())
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            Text(
                text = formatMediaPreviewClock(timeMs),
                color = Color.White,
                style = TextStyle(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum"
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.74f))
                    .padding(horizontal = 10.dp, vertical = 3.dp)
            )
        }
    }
}

@Composable
private fun ThumbnailFrameCanvas(frame: VideoThumbnailFrame, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val dstW = size.width.roundToInt().coerceAtLeast(1)
        val dstH = size.height.roundToInt().coerceAtLeast(1)
        val srcW = frame.srcSize.width.coerceAtLeast(1)
        val srcH = frame.srcSize.height.coerceAtLeast(1)
        val srcAspect = srcW.toFloat() / srcH
        val dstAspect = dstW.toFloat() / dstH

        // Center-crop inside the rounded preview card so there are no black letterbox bars.
        val cropX: Int
        val cropY: Int
        val cropW: Int
        val cropH: Int
        if (srcAspect > dstAspect) {
            cropH = srcH
            cropW = (srcH * dstAspect).roundToInt().coerceIn(1, srcW)
            cropX = frame.srcOffset.x + (srcW - cropW) / 2
            cropY = frame.srcOffset.y
        } else {
            cropW = srcW
            cropH = (srcW / dstAspect).roundToInt().coerceIn(1, srcH)
            cropX = frame.srcOffset.x
            cropY = frame.srcOffset.y + (srcH - cropH) / 2
        }

        val safeSrcX = cropX.coerceIn(0, (frame.bitmap.width - 1).coerceAtLeast(0))
        val safeSrcY = cropY.coerceIn(0, (frame.bitmap.height - 1).coerceAtLeast(0))
        val safeSrcW = cropW.coerceIn(1, (frame.bitmap.width - safeSrcX).coerceAtLeast(1))
        val safeSrcH = cropH.coerceIn(1, (frame.bitmap.height - safeSrcY).coerceAtLeast(1))

        drawImage(
            image = frame.bitmap,
            srcOffset = IntOffset(safeSrcX, safeSrcY),
            srcSize = IntSize(safeSrcW, safeSrcH),
            dstOffset = IntOffset.Zero,
            dstSize = IntSize(dstW, dstH),
            filterQuality = FilterQuality.Medium
        )
    }
}

@Composable
private fun ThumbnailShimmerPlaceholder(modifier: Modifier = Modifier) {
    val shift by rememberInfiniteTransition(label = "thumbShimmer").animateFloat(
        initialValue = -1f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "thumbShimmerShift"
    )
    Canvas(modifier) {
        val w = size.width
        drawRect(Color(0xFF1A1A1E))
        drawRect(
            brush = Brush.linearGradient(
                colors = listOf(Color.Transparent, Color.White.copy(alpha = 0.14f), Color.Transparent),
                start = Offset(w * (shift - 0.5f), 0f),
                end = Offset(w * (shift + 0.5f), size.height)
            )
        )
    }
}
