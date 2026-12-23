package info.dvkr.screenstream.ui.preview

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** A small translucent pill over a full-screen picture, the grabber's and the stream's; a plain label without [onClick]. */
@Composable
internal fun ControlPill(
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val pillContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            content()
        }
    }
    val color = Color.Black.copy(alpha = 0.55F)
    if (onClick != null) {
        Surface(onClick = onClick, modifier = modifier, enabled = enabled, shape = CircleShape, color = color, contentColor = Color.White, content = pillContent)
    } else {
        Surface(modifier = modifier, shape = CircleShape, color = color, contentColor = Color.White, content = pillContent)
    }
}
