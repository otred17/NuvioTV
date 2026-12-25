package com.nuvio.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text

/** Display source-order position only for the two ranked discovery rows. Not focusable. */
@Composable
internal fun RankedCatalogBadge(rank: Int, modifier: Modifier = Modifier) {
    if (rank !in 1..10) return
    Text(
        text = rank.toString(), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold,
        modifier = modifier.background(Color.Black.copy(alpha = 0.76f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

@Composable
internal fun RankedCatalogCard(rank: Int?, showBadge: Boolean = true, content: @Composable () -> Unit) {
    if (rank == null) {
        content()
    } else {
        androidx.compose.foundation.layout.Box {
            content()
            if (showBadge) RankedCatalogBadge(rank, Modifier.align(androidx.compose.ui.Alignment.TopStart).padding(6.dp))
        }
    }
}
