package com.x3dled.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.x3dled.core.model.LedCloud
import com.x3dled.core.model.LedStatus

/**
 * 1D linear visualization of an LED strip (`0 .. ledCount - 1`) showing per-LED status
 * (Green = Measured, Magenta = Interpolated, Red = Unseen), tick labels, active physical
 * range, trailing unseen count, and largest interior gap.
 */
@Composable
fun LedStripStatusBar(cloud: LedCloud, modifier: Modifier = Modifier) {
    val summary =
        remember(cloud) {
            val leds = cloud.leds
            val measuredIndices = leds.filter { it.status == LedStatus.MEASURED }.map { it.index }
            val firstMeas = measuredIndices.minOrNull()
            val lastMeas = measuredIndices.maxOrNull()
            var trailingUnseen = 0
            for (i in leds.lastIndex downTo 0) {
                if (leds[i].status == LedStatus.UNSEEN) trailingUnseen++ else break
            }
            var maxInteriorGap = 0
            var curGap = 0
            for (p in leds) {
                if (firstMeas != null && lastMeas != null && p.index in firstMeas..lastMeas) {
                    if (p.status != LedStatus.MEASURED) {
                        curGap++
                        if (curGap > maxInteriorGap) maxInteriorGap = curGap
                    } else {
                        curGap = 0
                    }
                }
            }
            Triple(
                if (firstMeas != null && lastMeas != null) "$firstMeas..$lastMeas" else "none",
                trailingUnseen,
                maxInteriorGap
            )
        }

    Column(
        modifier = modifier.fillMaxWidth().testTag("led_strip_status_bar"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Canvas(
            modifier =
            Modifier
                .fillMaxWidth()
                .height(16.dp)
                .clip(RoundedCornerShape(6.dp))
        ) {
            val leds = cloud.leds
            val count = leds.size.coerceAtLeast(1)
            val segW = size.width / count.toFloat()
            for (i in leds.indices) {
                val c =
                    when (leds[i].status) {
                        LedStatus.MEASURED -> Color(0xFF22C55E)
                        LedStatus.INTERPOLATED -> Color(0xFFE879F9)
                        LedStatus.UNSEEN -> Color(0xFFEF4444)
                    }
                drawRect(
                    color = c,
                    topLeft = Offset(i * segW, 0f),
                    size = Size(segW.coerceAtLeast(1.2f), size.height)
                )
            }
        }

        val lastIdx = (cloud.ledCount - 1).coerceAtLeast(0)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "0",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "${lastIdx / 4}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "${lastIdx / 2}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "${(lastIdx * 3) / 4}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "$lastIdx",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Text(
            text =
            "Active span: ${summary.first} • Max gap: ${summary.third} • " +
                "Trailing unseen: ${summary.second}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
