package com.x3dled.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Park
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.x3dled.app.X3dLedApplication
import com.x3dled.app.di.AppContainer
import com.x3dled.app.ui.connect.ConnectScreen
import com.x3dled.app.ui.connect.ConnectViewModel
import com.x3dled.app.ui.lab.LabScreen
import com.x3dled.app.ui.lab.LabViewModel
import com.x3dled.app.ui.play.PlayScreen
import com.x3dled.app.ui.play.PlayViewModel
import com.x3dled.app.ui.scan.ScanScreen
import com.x3dled.app.ui.scan.ScanViewModel
import com.x3dled.app.ui.trees.TreesScreen
import com.x3dled.app.ui.trees.TreesViewModel

enum class AppTab(val route: String, val label: String, val icon: ImageVector) {
    Connect("connect", "Connect", Icons.Filled.Wifi),
    Scan("scan", "Scan", Icons.Filled.CameraAlt),
    Play("play", "Play", Icons.Filled.PlayArrow),
    Trees("trees", "Trees", Icons.Filled.Park),
    Lab("lab", "Lab", Icons.Filled.Science)
}

@Composable
fun X3dLedApp(modifier: Modifier = Modifier, containerOverride: AppContainer? = null) {
    val context = LocalContext.current
    val container = containerOverride ?: (context.applicationContext as X3dLedApplication).container
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    fun navigateToTab(tab: AppTab) {
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        modifier = modifier,
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    val selected =
                        currentDestination?.hierarchy?.any { it.route == tab.route } == true
                    NavigationBarItem(
                        selected = selected,
                        onClick = { navigateToTab(tab) },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                        modifier = Modifier.testTag("nav_tab_${tab.route}")
                    )
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = AppTab.Connect.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(AppTab.Connect.route) {
                val vm: ConnectViewModel =
                    viewModel(key = "connect") {
                        ConnectViewModel(
                            wledRepository = container.wledRepository,
                            discoveryService = container.wledDiscoveryService
                        )
                    }
                ConnectScreen(
                    viewModel = vm,
                    onContinueToScan = { navigateToTab(AppTab.Scan) }
                )
            }
            composable(AppTab.Scan.route) {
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
                    onTreeSaved = { navigateToTab(AppTab.Play) }
                )
            }
            composable(AppTab.Play.route) {
                val vm: PlayViewModel =
                    viewModel(key = "play") {
                        PlayViewModel(
                            treeProfileStore = container.treeProfileStore,
                            wledRepository = container.wledRepository,
                            playbackController = container.playbackController
                        )
                    }
                PlayScreen(viewModel = vm)
            }
            composable(AppTab.Trees.route) {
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
                    onRescanProfile = { navigateToTab(AppTab.Scan) }
                )
            }
            composable(AppTab.Lab.route) {
                val vm: LabViewModel =
                    viewModel(key = "lab") {
                        LabViewModel(
                            appContext = container.appContext,
                            wledRepository = container.wledRepository,
                            treeProfileStore = container.treeProfileStore
                        )
                    }
                LabScreen(viewModel = vm)
            }
        }
    }
}
