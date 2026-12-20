package com.reneclaus.x3dled.app.ui.scan

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.reneclaus.x3dled.app.scan.ScanResult
import com.reneclaus.x3dled.app.ui.components.LedLegend
import com.reneclaus.x3dled.app.ui.components.LedStatusColors
import com.reneclaus.x3dled.app.ui.components.LedStripStatusBar
import com.reneclaus.x3dled.app.ui.components.LegendItem
import com.reneclaus.x3dled.app.ui.components.TreeMapView
import com.reneclaus.x3dled.core.colorscan.TreeSize
import com.reneclaus.x3dled.core.model.LedChange
import com.reneclaus.x3dled.core.model.ScanComparison
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Colors of what a scan did to each LED. */
object LedChangeColors {
    val Kept = LedStatusColors.Measured
    /**
     * Already found, on a rescan: a dark green that stays in the background, so the few new
     * (blue) and relocated (amber) LEDs stand out among hundreds of unchanged ones.
     */
    val KeptOnRescan = Color(0xFF15803D)
    val New = Color(0xFF2563EB)
    val Moved = Color(0xFFFBBF24)
    /** Purple, as the saved tree will show them (placed along the strand, "Estimated"). */
    val Missing = LedStatusColors.Estimated

    fun of(change: LedChange?, rescan: Boolean = false): Color =
        when (change) {
            LedChange.KEPT -> if (rescan) KeptOnRescan else Kept
            LedChange.NEW -> New
            LedChange.MOVED -> Moved
            LedChange.MISSING, null -> Missing
        }
}

/** Legend entries for [comparison]: a rescan tells what changed, a first scan found vs missing. */
fun changeLegend(comparison: ScanComparison): List<LegendItem> =
    if (comparison.hadPrevious) {
        listOf(
            LegendItem(LedChangeColors.KeptOnRescan, "Already found", comparison.count(LedChange.KEPT)),
            LegendItem(LedChangeColors.New, "Newly found", comparison.count(LedChange.NEW)),
            LegendItem(LedChangeColors.Moved, "Relocated", comparison.count(LedChange.MOVED)),
            LegendItem(LedChangeColors.Missing, "Still missing", comparison.missing)
        )
    } else {
        listOf(
            LegendItem(LedChangeColors.Kept, "Found", comparison.count(LedChange.KEPT)),
            LegendItem(LedChangeColors.Missing, "Missing", comparison.missing)
        )
    }

/**
 * What a finished scan found: the tree in 3D (all the spare height) and as a strip, colored by
 * what changed against the tree's earlier map, then save (a new tree, or an update of the
 * rescanned one) or discard (red, asks first). The height of the lights is the estimate from the
 * LED spacing ([ScanResult.neighborSpacingM]); a measured height typed over it sizes the tree
 * ([TreeSize]). The callbacks get the typed height, or null when it was left as estimated.
 */
@Composable
fun ScanResultPage(
    result: ScanResult,
    onSave: (name: String, heightM: Double?) -> Unit,
    onUpdate: (heightM: Double?) -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
    /** Being saved: the buttons wait. */
    saving: Boolean = false
) {
    val rescan = result.rescan
    val cloud = result.cloud
    var name by remember(result) {
        mutableStateOf(
            rescan?.let { "${it.name} (rescan)" }
                ?: ("Tree " + SimpleDateFormat("MMM d HH:mm", Locale.getDefault()).format(Date()))
        )
    }
    val estimatedHeight = result.treeHeightM?.let { "%.2f".format(Locale.US, it) }.orEmpty()
    var heightText by remember(result) { mutableStateOf(estimatedHeight) }
    val heightValid = heightText.isBlank() || parseHeightM(heightText) != null
    // Left as estimated (or cleared): the map keeps the size the solve gave it.
    val heightM = if (heightText.trim() == estimatedHeight) null else parseHeightM(heightText)
    var confirmDiscard by remember { mutableStateOf(false) }
    BackHandler(enabled = !saving) { confirmDiscard = true }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard this scan?") },
            text = { Text("The result is not saved.") },
            confirmButton = {
                TextButton(
                    onClick = onDiscard,
                    modifier = Modifier.testTag("scan_discard_confirm")
                ) { Text("Discard", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text("Keep") }
            }
        )
    }

    Column(
        modifier =
        modifier
            .fillMaxSize()
            .padding(16.dp)
            .testTag("scan_result"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            if (rescan != null) "Rescan result" else "Scan result",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        if (cloud == null) {
            Text(result.summary, color = MaterialTheme.colorScheme.error)
            OutlinedButton(
                onClick = onDiscard,
                modifier = Modifier.testTag("scan_discard")
            ) { Text("Back to scan") }
            return@Column
        }
        val comparison = result.comparison ?: ScanComparison.compare(rescan?.cloud, cloud)
        val found = cloud.measuredCount
        Text(
            "Found $found of ${result.ledCount} LEDs" +
                (rescan?.let { " (was ${it.measured})" } ?: ""),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("scan_result_headline")
        )
        if (rescan != null) {
            result.keyframes?.let {
                Text(
                    "Solved from ${it.takes} scans together with \"${rescan.name}\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        val changeByIndex = comparison.changes
        val isRescan = comparison.hadPrevious
        TreeMapView(
            cloud = cloud,
            ledColor = { LedChangeColors.of(changeByIndex.getOrNull(it.index), isRescan) },
            // On a rescan the changed LEDs are the news: drawn larger and on top of the rest.
            highlight = if (isRescan) {
                { changeByIndex.getOrNull(it.index).let { c -> c == LedChange.NEW || c == LedChange.MOVED } }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth().weight(1f).testTag("scan_result_3d")
        )
        LedStripStatusBar(
            cloud = cloud,
            colorOf = { LedChangeColors.of(changeByIndex.getOrNull(it), isRescan) }
        )
        LedLegend(changeLegend(comparison), modifier = Modifier.testTag("scan_result_legend"))
        Text(
            result.summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(if (rescan != null) "Name for a new tree" else "Tree name") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("scan_tree_name")
            )
            if (result.treeHeightM != null) {
                OutlinedTextField(
                    value = heightText,
                    onValueChange = { heightText = it },
                    label = { Text("Height (m)") },
                    singleLine = true,
                    isError = !heightValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.width(112.dp).testTag("scan_tree_height")
                )
            }
        }
        if (result.treeHeightM != null) {
            Text(
                "Lowest to highest LED, estimated from the LED spacing. Measure it to size the tree exactly.",
                style = MaterialTheme.typography.bodySmall,
                color = if (heightValid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
            )
        }
        val canSave = !saving && heightValid
        val save = { onSave(name.trim().ifEmpty { "Tree" }, heightM) }
        if (rescan != null) {
            Button(
                onClick = { onUpdate(heightM) },
                enabled = canSave,
                modifier = Modifier.fillMaxWidth().testTag("scan_update")
            ) { Text("Update \"${rescan.name}\"") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { confirmDiscard = true },
                enabled = !saving,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                modifier = Modifier.weight(1f).testTag("scan_discard")
            ) { Text("Discard") }
            if (rescan != null) {
                OutlinedButton(
                    onClick = save,
                    enabled = canSave,
                    modifier = Modifier.weight(1f).testTag("scan_save")
                ) { Text("Save as new tree", maxLines = 1) }
            } else {
                Button(
                    onClick = save,
                    enabled = canSave,
                    modifier = Modifier.weight(1f).testTag("scan_save")
                ) { Text("Save tree") }
            }
        }
    }
}

/** A height typed on the result page: meters within [TreeSize]'s range ("," as decimal point too), else null. */
internal fun parseHeightM(text: String): Double? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in TreeSize.MIN_HEIGHT_M..TreeSize.MAX_HEIGHT_M }
