package com.helmet.guard.ui

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.helmet.guard.AppGraph
import com.helmet.guard.service.HelmetGuardService
import com.helmet.guard.ui.components.AppUpdateDialog
import com.helmet.guard.ui.components.EmergencyDialog
import com.helmet.guard.ui.components.LowBatteryDialog
import com.helmet.guard.ui.icons.GuardIcons
import com.helmet.guard.ui.icons.HealthAndSafety
import com.helmet.guard.ui.screens.AnnouncementSettingsScreen
import com.helmet.guard.ui.screens.ContactsScreen
import com.helmet.guard.ui.screens.DeviceScreen
import com.helmet.guard.ui.screens.HistoryScreen
import com.helmet.guard.ui.screens.HomeScreen
import com.helmet.guard.ui.screens.SettingsScreen
import com.helmet.guard.ui.screens.TelemetryScreen

private data class Destination(val route: String, val label: String, val icon: ImageVector)
private val destinations = listOf(
    Destination("home", "守护", Icons.Outlined.HealthAndSafety),
    Destination("device", "设备", GuardIcons.Helmet),
    Destination("telemetry", "数据", GuardIcons.Waveform),
    Destination("history", "记录", GuardIcons.History),
    Destination("settings", "设置", Icons.Outlined.Settings)
)

@Composable
fun GuardApp(
    graph: AppGraph,
    requestCorePermissions: (afterResult: () -> Unit) -> Unit,
    startMonitoring: () -> Unit,
    stopMonitoring: () -> Unit,
    associateCompanion: () -> Unit,
    runServiceAction: (String, Intent.() -> Unit) -> Unit
) {
    EmergencyDialog(graph)
    LowBatteryDialog(graph)
    AppUpdateDialog(graph)
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    val navigateTopLevel: (String) -> Unit = { targetRoute ->
        if (route != targetRoute) {
            if (targetRoute == "home") {
                val popped = navController.popBackStack("home", inclusive = false)
                if (!popped) {
                    navController.navigate("home") {
                        popUpTo(navController.graph.findStartDestination().id) { inclusive = false }
                        launchSingleTop = true
                        restoreState = false
                    }
                }
            } else {
                navController.navigate(targetRoute) {
                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(graph) {
        graph.runtime.messages.collect { snackbarHostState.showSnackbar(it) }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (route in destinations.map { it.route }) {
                Column {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp
                    ) {
                        val itemColors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        destinations.forEach { item ->
                            val selected = route == item.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTopLevel(item.route) },
                                icon = { Icon(item.icon, null) },
                                label = { Text(item.label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium) },
                                colors = itemColors
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        NavHost(navController, "home", Modifier.padding(padding)) {
            composable("home") {
                HomeScreen(
                    graph,
                    requestCorePermissions,
                    startMonitoring,
                    stopMonitoring,
                    { navigateTopLevel("telemetry") },
                    { navController.navigate("contacts") },
                    runServiceAction
                )
            }
            composable("device") {
                DeviceScreen(
                    graph,
                    requestCorePermissions,
                    { runServiceAction(HelmetGuardService.ACTION_CONNECT_ONLY, {}) },
                    associateCompanion
                )
            }
            composable("telemetry") { TelemetryScreen(graph, startMonitoring, runServiceAction) }
            composable("history") { HistoryScreen(graph) }
            composable("settings") {
                SettingsScreen(
                    graph,
                    requestCorePermissions,
                    { navController.navigate("contacts") },
                    { navController.navigate("announcements") },
                    runServiceAction
                )
            }
            composable("contacts") { ContactsScreen(graph) { navController.popBackStack() } }
            composable("announcements") { AnnouncementSettingsScreen(graph) { navController.popBackStack() } }
        }
    }
}
