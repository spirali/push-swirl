package org.kreatrix.pushswirl

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Fades a scrollable list out at its top and/or bottom edge while there is more to scroll that
 * way, as a hint that it continues. The conditions are lambdas so they are read at draw time:
 * scrolling only redraws, it does not recompose.
 *
 * Typical use: `Modifier.scrollFadeEdges({ state.canScrollBackward }, { state.canScrollForward })`.
 */
fun Modifier.scrollFadeEdges(
    canScrollUp: () -> Boolean,
    canScrollDown: () -> Boolean,
    length: Dp = 40.dp
): Modifier = this
    // Offscreen, so the DstIn masks below fade this content only, not what is behind it.
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val fade = length.toPx().coerceAtMost(size.height / 2)
        if (canScrollUp()) {
            drawRect(
                brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = 0f, endY = fade),
                size = Size(size.width, fade),
                blendMode = BlendMode.DstIn
            )
        }
        if (canScrollDown()) {
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(Color.Black, Color.Transparent), startY = size.height - fade, endY = size.height
                ),
                topLeft = Offset(0f, size.height - fade),
                size = Size(size.width, fade),
                blendMode = BlendMode.DstIn
            )
        }
    }
