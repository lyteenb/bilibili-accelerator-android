package io.github.jh_mmm.biliaccelerator.ui.navigation

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.jh_mmm.biliaccelerator.core.AcceleratorConfig
import io.github.jh_mmm.biliaccelerator.core.RewriteLogEntry
import io.github.jh_mmm.biliaccelerator.core.StatsSnapshot
import io.github.jh_mmm.biliaccelerator.ui.MainActivity.ActivationState
import io.github.jh_mmm.biliaccelerator.ui.about.AboutScreen
import io.github.jh_mmm.biliaccelerator.ui.components.AcceleratorBottomBar
import io.github.jh_mmm.biliaccelerator.ui.dashboard.DashboardScreen
import io.github.jh_mmm.biliaccelerator.ui.settings.SettingsScreen
import io.github.jh_mmm.biliaccelerator.ui.theme.LocalReducedMotion
import io.github.jh_mmm.biliaccelerator.ui.theme.UiPreferences

@Composable
fun AcceleratorApp(
    state: ActivationState,
    snapshot: StatsSnapshot,
    config: AcceleratorConfig,
    onConfigChange: (AcceleratorConfig) -> Unit,
    uiPreferences: UiPreferences,
    onUiPreferencesChange: (UiPreferences) -> Unit,
    onClearStats: () -> Unit,
    onExportDiagnostic: () -> Unit,
    onDownloadDebugReport: () -> Unit,
    onRefresh: () -> Unit,
    onLogClick: (RewriteLogEntry) -> Unit,
    uposEntries: List<String>,
    uposValues: List<String>,
    versionName: String,
    versionCode: Long
) {
    var currentDestination by rememberSaveable { mutableStateOf(TopLevelDestination.DASHBOARD) }
    var bottomBarHeightPx by remember { mutableIntStateOf(0) }
    val bottomPadding = maxOf(88.dp, with(LocalDensity.current) { bottomBarHeightPx.toDp() })
    val reducedMotion = LocalReducedMotion.current

    Box(modifier = Modifier.fillMaxSize()) {
        Crossfade(
            targetState = currentDestination,
            animationSpec = if (reducedMotion) snap() else tween(),
            label = "tab_crossfade",
            modifier = Modifier.fillMaxSize()
        ) { destination ->
            when (destination) {
                TopLevelDestination.DASHBOARD -> {
                    DashboardScreen(
                        state = state,
                        snapshot = snapshot,
                        config = config,
                        onRefresh = onRefresh,
                        onLogClick = onLogClick,
                        uposEntries = uposEntries,
                        uposValues = uposValues,
                        bottomContentPadding = bottomPadding
                    )
                }
                TopLevelDestination.SETTINGS -> {
                    SettingsScreen(
                        config = config,
                        onConfigChange = onConfigChange,
                        uiPreferences = uiPreferences,
                        onUiPreferencesChange = onUiPreferencesChange,
                        onClearStats = onClearStats,
                        onExportDiagnostic = onExportDiagnostic,
                        onDownloadDebugReport = onDownloadDebugReport,
                        uposEntries = uposEntries,
                        uposValues = uposValues,
                        bottomContentPadding = bottomPadding
                    )
                }
                TopLevelDestination.ABOUT -> {
                    AboutScreen(
                        versionName = versionName,
                        versionCode = versionCode,
                        bottomContentPadding = bottomPadding
                    )
                }
            }
        }

        AcceleratorBottomBar(
            destinations = TopLevelDestination.values().toList(),
            currentDestination = currentDestination,
            onNavigateToDestination = { currentDestination = it },
            modifier = Modifier.align(Alignment.BottomCenter)
                .onSizeChanged { bottomBarHeightPx = it.height }
        )
    }
}
