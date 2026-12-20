package com.reneclaus.x3dled.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.reneclaus.x3dled.core.model.LedCloud
import com.reneclaus.x3dled.core.model.LedStatus

/** Colors of the tree map's LED statuses, shared by the strip, the 3D view and their legends. */
object LedStatusColors {
    val Measured = Color(0xFF16A34A)
    val Estimated = Color(0xFFE879F9)
    val NotFound = Color(0xFFEF4444)

    fun of(status: LedStatus): Color =
        when (status) {
            LedStatus.MEASURED -> Measured
            LedStatus.INTERPOLATED -> Estimated
            LedStatus.UNSEEN -> NotFound
        }
}

/**
 * Linear visualization of the whole LED strip (`0 .. ledCount - 1`, one slice per LED): how
 * much of it is found, and whether the missing LEDs are together or spread out. Slices are
 * colored by status, or by [colorOf] (LED index to color) when given.
 */
@Composable
fun LedStripStatusBar(
    cloud: LedCloud,
    modifier: Modifier = Modifier,
    colorOf: ((Int) -> Color)? = null
) {
    Column(
        modifier = modifier.fillMaxWidth().testTag("led_strip_status_bar"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Canvas(
            modifier =
            Modifier
                .fillMaxWidth()
                .height(18.dp)
                .clip(RoundedCornerShape(6.dp))
        ) {
            val leds = cloud.leds
            val count = leds.size.coerceAtLeast(1)
            val segW = size.width / count.toFloat()
            for (i in leds.indices) {
                val c = colorOf?.invoke(leds[i].index) ?: LedStatusColors.of(leds[i].status)
                drawRect(
                    color = c,
                    topLeft = Offset(i * segW, 0f),
                    size = Size(segW.coerceAtLeast(1.2f), size.height)
                )
            }
        }
    }
}
