package com.nuvio.tv.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text

/** Draw the outline behind the original glyphs, without shading the artwork or changing layout. */
@OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)
@Composable
internal fun HeroOutlinedText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    outlined: Boolean = true
) {
    if (!outlined) {
        Text(text = text, style = style, color = color, modifier = modifier, maxLines = maxLines, overflow = overflow)
        return
    }
    val width = with(LocalDensity.current) { 2.dp.toPx() }
    Box(modifier = modifier) {
        Text(
            text = text, style = style.copy(drawStyle = Stroke(width = width, join = StrokeJoin.Round)),
            color = Color.Black, maxLines = maxLines, overflow = overflow,
            modifier = Modifier.clearAndSetSemantics { }
        )
        Text(text = text, style = style, color = color, maxLines = maxLines, overflow = overflow)
    }
}
