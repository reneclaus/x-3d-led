package com.reneclaus.x3dled.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.reneclaus.x3dled.app.X3dLedApplication
import com.reneclaus.x3dled.app.di.AppContainer
import com.reneclaus.x3dled.app.ui.components.ConnectButton
import com.reneclaus.x3dled.app.ui.components.TreesButton
import com.reneclaus.x3dled.app.ui.connect.ConnectScreen
import com.reneclaus.x3dled.app.ui.connect.ConnectViewModel
import com.reneclaus.x3dled.app.ui.play.PlayScreen
import com.reneclaus.x3dled.app.ui.play.PlayViewModel
import com.reneclaus.x3dled.app.ui.scan.ScanScreen
import com.reneclaus.x3dled.app.ui.scan.ScanViewModel
import com.reneclaus.x3dled.app.ui.trees.TreesScreen
import com.reneclaus.x3dled.app.ui.trees.TreesViewModel
import com.reneclaus.x3dled.app.wled.ConnectionState

/** The app's pages. Play is home; Trees opens over it; the scan page opens from Trees. */
object Routes {
    const val PLAY = "play"
    const val TREES = "trees"
    const val SCAN = "scan"
}

@Composable
fun X3dLedApp(modifier: Modifier = Modifier, containerOverride: AppContainer? = null) {
    val context = LocalContext.current
    val container = containerOverride ?: (context.applicationContext as X3dLedApplication).container
    val navController = rememberNavController()
    val connection by container.wledRepository.connectionState.collectAsStateWithLifecycle()
    val connected = connection is ConnectionState.Connected
    // With no tree selected, Play runs on the built-in demo tree and the Trees icon glows.
    val activeTree by container.treeProfileStore.activeProfile.collectAsStateWithLifecycle()
    var showConnect by rememberSaveable { mutableStateOf(false) }

    fun openTrees() {
        navController.navigate(Routes.TREES) { launchSingleTop = true }
    }

    fun leaveScan() {
        if (!navController.popBackStack(Routes.TREES, false)) openTrees()
    }

    Scaffold(modifier = modifier) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.PLAY,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(Routes.PLAY) {
                val vm: PlayViewModel =
                    viewModel(key = "play") {
                        PlayViewModel(
                            treeProfileStore = container.treeProfileStore,
                            wledRepository = container.wledRepository,
                            playbackController = container.playbackController,
                            gifLibrary = container.gifLibrary
                        )
                    }
                PlayScreen(
                    viewModel = vm,
                    topBarActions = {
                        // Connect rightmost, where it sits on the Trees page too.
                        TreesButton(onClick = ::openTrees, glowing = activeTree.isDemo)
                        ConnectButton(connected = connected, onClick = { showConnect = true })
                    }
                )
            }
            composable(Routes.TREES) {
                val vm: TreesViewModel =
                    viewModel(key = "trees") {
                        TreesViewModel(
                            store = container.treeProfileStore,
                            wledRepository = container.wledRepository,
                            playbackController = container.playbackController
                        )
                    }
                TreesScreen(
                    viewModel = vm,
                    onOpenScan = { navController.navigate(Routes.SCAN) },
                    onBack = { navController.popBackStack(Routes.PLAY, false) },
                    topBarActions = {
                        ConnectButton(connected = connected, onClick = { showConnect = true })
                    }
                )
            }
            composable(Routes.SCAN) {
                val vm: ScanViewModel =
                    viewModel(key = "scan") {
                        ScanViewModel(
                            appContext = container.appContext,
                            wledRepository = container.wledRepository,
                            treeProfileStore = container.treeProfileStore
                        )
                    }
                ScanScreen(
                    viewModel = vm,
                    onTreeSaved = ::leaveScan,
                    onClose = ::leaveScan,
                    topBarActions = {
                        // The scan needs the tree's controller: without one the button pulses red.
                        ConnectButton(connected = connected, onClick = { showConnect = true }, glowing = !connected)
                    }
                )
            }
        }
    }

    if (showConnect) {
        ConnectPanel(
            container = container,
            onDismiss = { showConnect = false }
        )
    }
}

/** The connection settings, as a panel over whichever page opened it. */
@Composable
private fun ConnectPanel(container: AppContainer, onDismiss: () -> Unit) {
    // Scoped to the activity, so the panel keeps its inputs and discovered devices between openings.
    val vm: ConnectViewModel =
        viewModel(key = "connect") {
            ConnectViewModel(
                wledRepository = container.wledRepository,
                discoveryService = container.wledDiscoveryService,
                deviceStore = container.wledDeviceStore
            )
        }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 24.dp).testTag("connect_panel")
        ) {
            ConnectScreen(viewModel = vm, onClose = onDismiss)
        }
    }
}
