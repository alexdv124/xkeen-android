package com.xkeen.android.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.filled.Dns
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.annotation.StringRes
import com.xkeen.android.R

sealed class Screen(val route: String, @StringRes val titleRes: Int, val icon: ImageVector) {
    data object Dashboard : Screen("dashboard", R.string.tab_dashboard, Icons.Default.Dashboard)
    data object Proxies : Screen("proxies", R.string.tab_proxies, Icons.Default.Dns)
    data object Routing : Screen("routing", R.string.tab_routing, Icons.AutoMirrored.Filled.AltRoute)
    data object Logs : Screen("logs", R.string.tab_logs, Icons.Default.Description)

    companion object {
        val tabs = listOf(Dashboard, Proxies, Routing, Logs)
    }
}
