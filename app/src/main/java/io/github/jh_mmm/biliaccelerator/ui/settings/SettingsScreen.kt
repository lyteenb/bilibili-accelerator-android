package io.github.jh_mmm.biliaccelerator.ui.settings

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AltRoute
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jh_mmm.biliaccelerator.R
import io.github.jh_mmm.biliaccelerator.core.AcceleratorConfig
import io.github.jh_mmm.biliaccelerator.core.BiliAcceleratorCore
import io.github.jh_mmm.biliaccelerator.ui.components.AcceleratorPage
import io.github.jh_mmm.biliaccelerator.ui.components.PreferenceActionItem
import io.github.jh_mmm.biliaccelerator.ui.components.PreferenceDivider
import io.github.jh_mmm.biliaccelerator.ui.components.PreferenceDropdownItem
import io.github.jh_mmm.biliaccelerator.ui.components.PreferenceGroupCard
import io.github.jh_mmm.biliaccelerator.ui.components.PreferenceGroupTitle
import io.github.jh_mmm.biliaccelerator.ui.components.PreferenceSliderItem
import io.github.jh_mmm.biliaccelerator.ui.components.PreferenceSwitchItem
import io.github.jh_mmm.biliaccelerator.ui.theme.LocalReducedMotion
import io.github.jh_mmm.biliaccelerator.ui.theme.TagPcdn
import io.github.jh_mmm.biliaccelerator.ui.theme.UiPreferences
import io.github.jh_mmm.biliaccelerator.ui.theme.UiStyle
import io.github.jh_mmm.biliaccelerator.ui.theme.UiThemeMode
import io.github.jh_mmm.biliaccelerator.ui.theme.isAcceleratorDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.math.roundToInt

enum class SettingsSubPage {
    MAIN,
    MCDN,
    BTR
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, ExperimentalAnimationApi::class)
@Composable
fun SettingsScreen(
    config: AcceleratorConfig,
    onConfigChange: (AcceleratorConfig) -> Unit,
    uiPreferences: UiPreferences,
    onUiPreferencesChange: (UiPreferences) -> Unit,
    onClearStats: () -> Unit,
    onExportDiagnostic: () -> Unit,
    onDownloadDebugReport: () -> Unit,
    uposEntries: List<String>,
    uposValues: List<String>,
    bottomContentPadding: Dp = 80.dp
) {
    var currentSubPage by rememberSaveable { mutableStateOf(SettingsSubPage.MAIN) }
    val reducedMotion = LocalReducedMotion.current
    val subPageState = remember { SeekableTransitionState(currentSubPage) }
    val subPageTransition = rememberTransition(subPageState, label = "settings_subpage_crossfade")
    var backGestureActive by remember { mutableStateOf(false) }
    LaunchedEffect(currentSubPage, backGestureActive, reducedMotion) {
        if (!backGestureActive) {
            if (reducedMotion) subPageState.snapTo(currentSubPage)
            else subPageState.animateTo(currentSubPage)
        }
    }
    val moduleDisabledReason = if (config.enabled) null else {
        stringResource(R.string.summary_requires_setting, stringResource(R.string.label_module_enabled))
    }
    val btrDisabledReason = moduleDisabledReason ?: if (config.enableBtr) null else {
        stringResource(R.string.summary_requires_setting, stringResource(R.string.label_enable_btr))
    }
    val mcdnDisabledReason = moduleDisabledReason ?: if (config.proxyMcdn) null else {
        stringResource(R.string.summary_requires_setting, stringResource(R.string.label_enable_mcdn_proxy))
    }

    var showUposDialog by rememberSaveable { mutableStateOf(false) }
    var showSpeedTestDialog by rememberSaveable { mutableStateOf(false) }
    var showProxyHostDialog by rememberSaveable { mutableStateOf(false) }
    var showCustomCdnDialog by rememberSaveable { mutableStateOf(false) }
    var showMcdnStrategyDialog by rememberSaveable { mutableStateOf(false) }
    var showStyleDialog by rememberSaveable { mutableStateOf(false) }
    var showThemeModeDialog by rememberSaveable { mutableStateOf(false) }
    var showConfirmClearDialog by rememberSaveable { mutableStateOf(false) }

    PredictiveBackHandler(enabled = currentSubPage != SettingsSubPage.MAIN) { progress ->
        backGestureActive = true
        try {
            if (!reducedMotion && subPageState.currentState != currentSubPage) {
                subPageState.snapTo(currentSubPage)
            }
            progress.collect {
                if (!reducedMotion) subPageState.seekTo(it.progress, SettingsSubPage.MAIN)
            }
            currentSubPage = SettingsSubPage.MAIN
        } finally {
            backGestureActive = false
        }
    }

    // Dialog 1: Select UPOS
    if (showUposDialog) {
        SingleChoiceDialog(
            title = "首选 UPOS 调度镜像",
            items = uposEntries,
            selectedIndex = uposValues.indexOf(config.targetHost).coerceAtLeast(0),
            onSelect = { index ->
                val newHost = uposValues[index]
                onConfigChange(config.copy(targetHost = newHost))
                showUposDialog = false
            },
            onDismiss = { showUposDialog = false }
        )
    }

    // Dialog 1.2: UPOS Speed Test
    if (showSpeedTestDialog) {
        UposSpeedTestDialog(
            uposEntries = uposEntries,
            uposValues = uposValues,
            currentTargetHost = config.targetHost,
            onSelectTargetHost = { newHost ->
                onConfigChange(config.copy(targetHost = newHost))
                showSpeedTestDialog = false
            },
            onDismiss = { showSpeedTestDialog = false }
        )
    }

    // Dialog 1.5: Select MCDN Proxy Host
    if (showProxyHostDialog) {
        ProxyHostDialog(
            currentHost = config.proxyHost,
            onSelect = { newHost ->
                onConfigChange(config.copy(proxyHost = newHost))
                showProxyHostDialog = false
            },
            onDismiss = { showProxyHostDialog = false }
        )
    }

    // Dialog 1.5b: Custom CDN pool
    if (showCustomCdnDialog) {
        CustomCdnPoolDialog(
            customPool = config.customCdnPool,
            proxyHost = BiliAcceleratorCore.resolveProxyHost(config),
            onSave = { newPool ->
                onConfigChange(config.copy(customCdnPool = newPool))
                showCustomCdnDialog = false
            },
            onDismiss = { showCustomCdnDialog = false }
        )
    }

    // Dialog 1.6: Select MCDN Strategy
    if (showMcdnStrategyDialog) {
        McdnStrategyDialog(
            currentStrategy = config.mcdnStrategy,
            onSelect = { newStrategy ->
                onConfigChange(config.copy(mcdnStrategy = newStrategy))
                showMcdnStrategyDialog = false
            },
            onDismiss = { showMcdnStrategyDialog = false }
        )
    }

    // Dialog 2: Select UI Style
    if (showStyleDialog) {
        val styles = UiStyle.values()
        SingleChoiceDialog(
            title = "界面渲染风格",
            items = styles.map { it.label },
            selectedIndex = styles.indexOf(uiPreferences.style),
            onSelect = { index ->
                onUiPreferencesChange(uiPreferences.copy(style = styles[index]))
                showStyleDialog = false
            },
            onDismiss = { showStyleDialog = false }
        )
    }

    // Dialog 3: Select Theme Mode
    if (showThemeModeDialog) {
        val modes = UiThemeMode.values()
        SingleChoiceDialog(
            title = "主题外观模式",
            items = modes.map { it.label },
            selectedIndex = modes.indexOf(uiPreferences.themeMode),
            onSelect = { index ->
                onUiPreferencesChange(uiPreferences.copy(themeMode = modes[index]))
                showThemeModeDialog = false
            },
            onDismiss = { showThemeModeDialog = false }
        )
    }

    // Dialog 4: Confirm Clear
    if (showConfirmClearDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmClearDialog = false },
            title = { Text(stringResource(R.string.dialog_clear_title)) },
            text = { Text(stringResource(R.string.dialog_clear_message)) },
            confirmButton = {
                TextButton(onClick = {
                    onClearStats()
                    showConfirmClearDialog = false
                }) {
                    Text(stringResource(R.string.dialog_confirm), color = TagPcdn)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmClearDialog = false }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            },
            shape = RoundedCornerShape(20.dp)
        )
    }

    subPageTransition.Crossfade(
        animationSpec = if (reducedMotion) snap() else tween()
    ) { subPage ->
        when (subPage) {
            SettingsSubPage.MAIN -> {
                AcceleratorPage(title = stringResource(R.string.title_settings)) { pagePadding, scrollBehavior ->
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pagePadding)
                            .nestedScroll(scrollBehavior.nestedScrollConnection),
                        contentPadding = PaddingValues(
                            start = 14.dp,
                            end = 14.dp,
                            top = 8.dp,
                            bottom = bottomContentPadding
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Group 1: 核心路由与拦截策略
                        item(key = "header-core") {
                            PreferenceGroupTitle(stringResource(R.string.group_core_routing))
                        }
                        item(key = "card-core") {
                            PreferenceGroupCard {
                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_module_enabled),
                                    summary = stringResource(R.string.summary_module_enabled),
                                    checked = config.enabled,
                                    onCheckedChange = { onConfigChange(config.copy(enabled = it)) },
                                    icon = Icons.Outlined.Route
                                )

                                PreferenceDivider()

                                val currentUposLabel = io.github.jh_mmm.biliaccelerator.ui.dashboard.resolveUposDisplayName(
                                    targetHost = config.targetHost,
                                    uposEntries = uposEntries,
                                    uposValues = uposValues
                                )

                                PreferenceDropdownItem(
                                    title = stringResource(R.string.label_target_host),
                                    summary = config.targetHost,
                                    selectedValue = currentUposLabel,
                                    onClick = { showUposDialog = true }
                                )

                                PreferenceDivider()

                                PreferenceActionItem(
                                    title = stringResource(R.string.label_speed_test),
                                    summary = stringResource(R.string.summary_speed_test),
                                    icon = Icons.Outlined.Speed,
                                    onClick = { showSpeedTestDialog = true }
                                )

                                PreferenceDivider()

                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_force_upos),
                                    summary = moduleDisabledReason ?: stringResource(R.string.summary_force_upos),
                                    checked = config.forceUpos,
                                    onCheckedChange = { onConfigChange(config.copy(forceUpos = it)) },
                                    enabled = config.enabled
                                )
                            }
                        }

                        // Group 2: PCDN 与流媒体优化
                        item(key = "header-network") {
                            PreferenceGroupTitle(stringResource(R.string.group_pcdn_network))
                        }
                        item(key = "card-network") {
                            PreferenceGroupCard {
                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_enable_pcdn_block),
                                    summary = moduleDisabledReason ?: stringResource(R.string.summary_enable_pcdn_block),
                                    checked = config.blockPcdn,
                                    onCheckedChange = { onConfigChange(config.copy(blockPcdn = it)) },
                                    icon = Icons.Outlined.Security,
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                // 1. MCDN 合并选项 -> 二级页面
                                val currentProxyLabel = when (config.proxyHost) {
                                    "proxy-tf-all-ws.bilivideo.com" -> "网宿"
                                    "proxy-tf-all-tx.bilivideo.com" -> "腾讯云"
                                    "proxy-tf-all-hw.bilivideo.com" -> "华为云"
                                    else -> config.proxyHost.substringBefore('.').removePrefix("proxy-")
                                }
                                val currentMcdnStrategyLabel = when (BiliAcceleratorCore.normalizeMcdnStrategy(config.mcdnStrategy)) {
                                    "proxy-v1" -> "仅中继资源"
                                    else -> "中继全部"
                                }
                                val mcdnSummary = if (!config.proxyMcdn) {
                                    "已停用 MCDN 中继代理 (点击进入策略配置)"
                                } else {
                                    "已启用 · $currentProxyLabel · $currentMcdnStrategyLabel (点击进入策略配置)"
                                }

                                PreferenceDropdownItem(
                                    title = "MCDN 策略配置",
                                    summary = moduleDisabledReason ?: mcdnSummary,
                                    selectedValue = if (config.proxyMcdn) "已开启" else "已停用",
                                    icon = Icons.Outlined.AltRoute,
                                    onClick = { currentSubPage = SettingsSubPage.MCDN },
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                // 2. BTR 合并选项 -> 二级页面
                                val btrThreadDesc = if (config.btrAutoConcurrency) "自适应 ${config.btrConcurrency} 线程" else "${config.btrConcurrency} 线程"
                                val btrChunkDesc = if (config.btrAutoChunkSize) "自适应 ${config.btrChunkSizeKb} KB" else "${config.btrChunkSizeKb} KB"
                                val btrSummary = if (!config.enableBtr) {
                                    "已停用多线程切片加速 (点击进入高级配置)"
                                } else {
                                    val episodeTag = if (config.enableEpisodeAcceleration) " · 剧集" else ""
                                    "已启用 · $btrThreadDesc · $btrChunkDesc · ${config.btrCdnPoolSize} 节点$episodeTag"
                                }

                                PreferenceDropdownItem(
                                    title = "BTR 并发切片加速",
                                    summary = moduleDisabledReason ?: btrSummary,
                                    selectedValue = if (config.enableBtr) "已开启" else "已停用",
                                    icon = Icons.Outlined.Bolt,
                                    onClick = { currentSubPage = SettingsSubPage.BTR },
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                PreferenceSwitchItem(
                                    title = "改写 Akamai 官方节点",
                                    summary = moduleDisabledReason ?: "默认放行官方 Akamai 线路；开启后将其重定向至首选 UPOS 镜像（适合当地 Akamai 连接较慢的情况）",
                                    checked = config.rewriteAkamai,
                                    onCheckedChange = { onConfigChange(config.copy(rewriteAkamai = it)) },
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                PreferenceSwitchItem(
                                    title = "放行 drm_tech_type=1 (NON)",
                                    summary = moduleDisabledReason ?: "默认开启。按 B 站枚举将 drm_tech_type=1 视为无加密流允许加速，仍拦截其余 DRM 信号；若遇加密内容异常可关闭",
                                    checked = config.allowDrmTechTypeOne,
                                    onCheckedChange = { onConfigChange(config.copy(allowDrmTechTypeOne = it)) },
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_port_heuristic),
                                    summary = moduleDisabledReason ?: stringResource(R.string.summary_port_heuristic),
                                    checked = config.portHeuristic,
                                    onCheckedChange = { onConfigChange(config.copy(portHeuristic = it)) },
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_enable_moss),
                                    summary = moduleDisabledReason ?: if (config.blockPcdn) {
                                        stringResource(R.string.summary_enable_moss)
                                    } else {
                                        stringResource(
                                            R.string.summary_requires_setting,
                                            stringResource(R.string.label_enable_pcdn_block)
                                        )
                                    },
                                    checked = config.enableMossHook,
                                    onCheckedChange = { onConfigChange(config.copy(enableMossHook = it)) },
                                    enabled = config.enabled && config.blockPcdn
                                )
                            }
                        }

                        // Group 3: 数据统计与诊断
                        item(key = "header-diag") {
                            PreferenceGroupTitle(stringResource(R.string.group_data_diag))
                        }
                        item(key = "card-diag") {
                            PreferenceGroupCard {
                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_enable_debug_logging),
                                    summary = stringResource(R.string.summary_enable_debug_logging),
                                    checked = config.enableDebugLogging,
                                    onCheckedChange = { onConfigChange(config.copy(enableDebugLogging = it)) },
                                    icon = Icons.Outlined.BugReport
                                )

                                PreferenceDivider()

                                PreferenceActionItem(
                                    title = stringResource(R.string.btn_export_diag),
                                    summary = stringResource(R.string.summary_export_diag),
                                    icon = Icons.Outlined.ContentCopy,
                                    onClick = onExportDiagnostic
                                )

                                PreferenceDivider()

                                PreferenceActionItem(
                                    title = stringResource(R.string.btn_download_debug_report),
                                    summary = if (config.enableDebugLogging) {
                                        stringResource(R.string.summary_download_debug_report)
                                    } else {
                                        stringResource(
                                            R.string.summary_requires_setting,
                                            stringResource(R.string.label_enable_debug_logging)
                                        )
                                    },
                                    icon = Icons.Outlined.BugReport,
                                    onClick = onDownloadDebugReport,
                                    enabled = config.enableDebugLogging
                                )

                                PreferenceDivider()

                                PreferenceActionItem(
                                    title = stringResource(R.string.btn_clear_stats),
                                    summary = stringResource(R.string.summary_clear_stats),
                                    icon = Icons.Outlined.Delete,
                                    tintColor = TagPcdn,
                                    onClick = { showConfirmClearDialog = true }
                                )
                            }
                        }

                        // Group 4: 界面风格与外观
                        item(key = "header-ui") {
                            PreferenceGroupTitle(stringResource(R.string.group_ui_appearance))
                        }
                        item(key = "card-ui") {
                            PreferenceGroupCard {
                                PreferenceDropdownItem(
                                    title = stringResource(R.string.label_ui_style),
                                    summary = stringResource(R.string.summary_ui_style),
                                    selectedValue = uiPreferences.style.label,
                                    icon = Icons.Outlined.Palette,
                                    onClick = { showStyleDialog = true }
                                )

                                PreferenceDivider()

                                PreferenceDropdownItem(
                                    title = stringResource(R.string.label_theme_mode),
                                    summary = stringResource(R.string.summary_theme_mode),
                                    selectedValue = uiPreferences.themeMode.label,
                                    onClick = { showThemeModeDialog = true }
                                )
                            }
                        }
                    }
                }
            }

            SettingsSubPage.MCDN -> {
                AcceleratorPage(
                    title = "MCDN 策略配置",
                    navigationIcon = {
                        IconButton(onClick = { currentSubPage = SettingsSubPage.MAIN }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "返回设置"
                            )
                        }
                    }
                ) { pagePadding, scrollBehavior ->
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pagePadding)
                            .nestedScroll(scrollBehavior.nestedScrollConnection),
                        contentPadding = PaddingValues(
                            start = 14.dp,
                            end = 14.dp,
                            top = 8.dp,
                            bottom = bottomContentPadding
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "header-mcdn-relay") {
                            PreferenceGroupTitle("MCDN 边缘节点中继与调度")
                        }
                        item(key = "card-mcdn-relay") {
                            PreferenceGroupCard {
                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_enable_mcdn_proxy),
                                    summary = moduleDisabledReason ?: stringResource(R.string.summary_enable_mcdn_proxy),
                                    checked = config.proxyMcdn,
                                    onCheckedChange = { onConfigChange(config.copy(proxyMcdn = it)) },
                                    icon = Icons.Outlined.AltRoute,
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                val currentProxyLabel = when (config.proxyHost) {
                                    "proxy-tf-all-ws.bilivideo.com" -> "网宿"
                                    "proxy-tf-all-tx.bilivideo.com" -> "腾讯云"
                                    "proxy-tf-all-hw.bilivideo.com" -> "华为云"
                                    else -> config.proxyHost.substringBefore('.').removePrefix("proxy-")
                                }

                                PreferenceDropdownItem(
                                    title = stringResource(R.string.label_proxy_host),
                                    summary = mcdnDisabledReason ?: "当前中继: ${config.proxyHost}",
                                    selectedValue = currentProxyLabel,
                                    onClick = { showProxyHostDialog = true },
                                    enabled = config.enabled && config.proxyMcdn
                                )

                                PreferenceDivider()

                                val currentMcdnStrategyLabel = when (BiliAcceleratorCore.normalizeMcdnStrategy(config.mcdnStrategy)) {
                                    "proxy-v1" -> "仅中继资源 (/v1/resource/)"
                                    else -> "中继全部 (proxy-all)"
                                }

                                PreferenceDropdownItem(
                                    title = "MCDN 调度策略",
                                    summary = mcdnDisabledReason ?: "当前策略: $currentMcdnStrategyLabel",
                                    selectedValue = currentMcdnStrategyLabel.substringBefore(" ("),
                                    onClick = { showMcdnStrategyDialog = true },
                                    enabled = config.enabled && config.proxyMcdn
                                )
                            }
                        }
                    }
                }
            }

            SettingsSubPage.BTR -> {
                AcceleratorPage(
                    title = "BTR 并发切片加速",
                    navigationIcon = {
                        IconButton(onClick = { currentSubPage = SettingsSubPage.MAIN }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "返回设置"
                            )
                        }
                    }
                ) { pagePadding, scrollBehavior ->
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pagePadding)
                            .nestedScroll(scrollBehavior.nestedScrollConnection),
                        contentPadding = PaddingValues(
                            start = 14.dp,
                            end = 14.dp,
                            top = 8.dp,
                            bottom = bottomContentPadding
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "header-btr-main") {
                            PreferenceGroupTitle("BTR 多线程并发调度核心")
                        }
                        item(key = "card-btr-main") {
                            PreferenceGroupCard {
                                PreferenceSwitchItem(
                                    title = stringResource(R.string.label_enable_btr),
                                    summary = moduleDisabledReason ?: "通过本地回环代理并发拉取 Range 分片并执行多源 CDN 智能调度",
                                    checked = config.enableBtr,
                                    onCheckedChange = { onConfigChange(config.copy(enableBtr = it)) },
                                    icon = Icons.Outlined.Bolt,
                                    enabled = config.enabled
                                )

                                PreferenceDivider()

                                PreferenceSwitchItem(
                                    title = "BTR 自动动态线程调节",
                                    summary = btrDisabledReason ?: "开播和拖动进度后的前几片扩大预取窗口，随后回落到稳定并发",
                                    checked = config.btrAutoConcurrency,
                                    onCheckedChange = { onConfigChange(config.copy(btrAutoConcurrency = it)) },
                                    enabled = config.enabled && config.enableBtr
                                )

                                PreferenceDivider()

                                val slidersEnabled = config.enabled && config.enableBtr
                                // Local previews are committed only when the slider interaction finishes.
                                var previewConcurrency by remember(config.btrConcurrency, slidersEnabled) {
                                    mutableIntStateOf(config.btrConcurrency.coerceIn(2, 16))
                                }
                                val concurrencyDesc = when (previewConcurrency) {
                                    2 -> "2 线程"
                                    4 -> "4 线程"
                                    6 -> "6 线程"
                                    8 -> "8 线程"
                                    12 -> "12 线程"
                                    16 -> "16 线程"
                                    else -> "$previewConcurrency 线程"
                                }
                                val concurrencySummary = if (config.btrAutoConcurrency) {
                                    "基准设置: $concurrencyDesc，冲刺窗口按节点类型与预取预算调整"
                                } else {
                                    "固定并发: $concurrencyDesc"
                                }

                                PreferenceSliderItem(
                                    title = "BTR 并发线程数",
                                    summary = btrDisabledReason ?: concurrencySummary,
                                    value = previewConcurrency.toFloat(),
                                    onValueChange = { previewConcurrency = it.roundToInt() },
                                    onValueChangeFinished = {
                                        if (previewConcurrency != config.btrConcurrency) {
                                            onConfigChange(config.copy(btrConcurrency = previewConcurrency))
                                        }
                                    },
                                    valueRange = 2f..16f,
                                    steps = 13,
                                    showKeyPoints = true,
                                    keyPoints = listOf(2f, 4f, 6f, 8f, 12f, 16f),
                                    valueLabel = "$previewConcurrency 线程",
                                    enabled = slidersEnabled
                                )

                                PreferenceDivider()

                                var previewPool by remember(config.btrCdnPoolSize, slidersEnabled) {
                                    mutableIntStateOf(config.btrCdnPoolSize.coerceIn(1, 32))
                                }
                                val poolSummary = if (previewPool == 1) {
                                    "包含主节点。单源 UPOS 交给播放器直连"
                                } else {
                                    "最多 $previewPool 个节点，包含主节点"
                                }

                                PreferenceSliderItem(
                                    title = "并发 CDN 节点池",
                                    summary = btrDisabledReason ?: poolSummary,
                                    value = previewPool.toFloat(),
                                    onValueChange = { previewPool = it.roundToInt() },
                                    onValueChangeFinished = {
                                        if (previewPool != config.btrCdnPoolSize) {
                                            onConfigChange(config.copy(btrCdnPoolSize = previewPool))
                                        }
                                    },
                                    valueRange = 1f..32f,
                                    steps = 30,
                                    showKeyPoints = true,
                                    keyPoints = listOf(1f, 4f, 8f, 16f, 24f, 32f),
                                    valueLabel = "$previewPool 个节点",
                                    enabled = slidersEnabled
                                )

                                PreferenceDivider()

                                PreferenceActionItem(
                                    title = "自定义 CDN 节点池",
                                    summary = btrDisabledReason ?: if (config.customCdnPool.isEmpty()) {
                                        "未自定义，使用系统默认同区域 UPOS 节点池"
                                    } else {
                                        "已配置 ${config.customCdnPool.size} 个官方 CDN 节点"
                                    },
                                    onClick = { showCustomCdnDialog = true },
                                    enabled = slidersEnabled
                                )

                                PreferenceDivider()

                                PreferenceSwitchItem(
                                    title = "BTR 自适应切片尺寸",
                                    summary = btrDisabledReason ?: "根据视频体积与清晰度在 256KB~2MB 动态匹配切片大小，兼顾秒开与高码率吞吐",
                                    checked = config.btrAutoChunkSize,
                                    onCheckedChange = { onConfigChange(config.copy(btrAutoChunkSize = it)) },
                                    enabled = config.enabled && config.enableBtr
                                )

                                PreferenceDivider()

                                // 3. 基准分片大小 - 滑块调节
                                val chunkOptions = remember { listOf(256, 512, 1024, 2048) }
                                val savedChunkIndex = chunkOptions.indexOf(config.btrChunkSizeKb)
                                val initialChunkIndex = savedChunkIndex.takeIf { it >= 0 } ?: 1
                                var previewChunkIndex by remember(config.btrChunkSizeKb, slidersEnabled) {
                                    mutableIntStateOf(initialChunkIndex)
                                }
                                val previewChunkSize = if (savedChunkIndex < 0 && previewChunkIndex == initialChunkIndex) {
                                    config.btrChunkSizeKb
                                } else chunkOptions[previewChunkIndex]
                                val chunkSizeDesc = when (previewChunkSize) {
                                    256 -> "256 KB"
                                    512 -> "512 KB (标准均衡推荐)"
                                    1024 -> "1024 KB"
                                    2048 -> "2048 KB"
                                    else -> "$previewChunkSize KB"
                                }
                                val chunkSizeSummary = if (config.btrAutoChunkSize) {
                                    "基准: $chunkSizeDesc (自适应动态调节中)"
                                } else {
                                    "固定分片大小: $chunkSizeDesc"
                                }

                                PreferenceSliderItem(
                                    title = "基准分片大小",
                                    summary = btrDisabledReason ?: chunkSizeSummary,
                                    value = previewChunkIndex.toFloat(),
                                    onValueChange = { previewChunkIndex = it.roundToInt().coerceIn(0, chunkOptions.lastIndex) },
                                    onValueChangeFinished = {
                                        val finalSize = chunkOptions[previewChunkIndex]
                                        if (finalSize != config.btrChunkSizeKb) {
                                            onConfigChange(config.copy(btrChunkSizeKb = finalSize))
                                        }
                                    },
                                    valueRange = 0f..3f,
                                    steps = 2,
                                    showKeyPoints = true,
                                    keyPoints = listOf(0f, 1f, 2f, 3f),
                                    valueLabel = "$previewChunkSize KB",
                                    enabled = slidersEnabled
                                )
                            }
                        }

                        item(key = "header-btr-episode") {
                            PreferenceGroupTitle("专项场景加速")
                        }

                        item(key = "card-btr-episode") {
                            PreferenceGroupCard {
                                PreferenceSwitchItem(
                                    title = "剧集加速专属模式",
                                    summary = btrDisabledReason ?: "番剧、电影、纪录片等 PGC 内容启用同区域多源调度；试看流与 DRM 流保持原生直通",
                                    checked = config.enableEpisodeAcceleration,
                                    onCheckedChange = { onConfigChange(config.copy(enableEpisodeAcceleration = it)) },
                                    enabled = config.enabled && config.enableBtr
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SingleChoiceDialog(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .verticalScroll(rememberScrollState())
            ) {
                items.forEachIndexed { index, text ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = (index == selectedIndex),
                                role = Role.RadioButton,
                                onClick = { onSelect(index) }
                            )
                            .padding(vertical = 10.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = (index == selectedIndex),
                            onClick = null
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = text,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
private fun CustomCdnPoolDialog(
    customPool: List<String>,
    proxyHost: String,
    onSave: (List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    var textValue by rememberSaveable {
        mutableStateOf(customPool.joinToString("\n"))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义 CDN 节点池") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "每行填写一个官方 B 站 UPOS/CDN 域名。已知 PCDN、调度、中继、Akamai 和非官方节点会被过滤。留空可恢复默认同区域节点池。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                OutlinedTextField(
                    value = textValue,
                    onValueChange = { textValue = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp),
                    placeholder = {
                        Text(
                            "例:\nupos-sz-mirrorcos.bilivideo.com\nupos-sz-mirrorali.bilivideo.com",
                            fontSize = 12.sp
                        )
                    }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(BiliAcceleratorCore.normalizeCustomCdnPool(textValue.lines(), proxyHost))
            }) {
                Text("保存")
            }
        },
        dismissButton = {
            Row {
                if (customPool.isNotEmpty()) {
                    TextButton(onClick = { onSave(emptyList()) }) {
                        Text("恢复默认")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("取消")
                }
            }
        },
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
private fun ProxyHostDialog(
    currentHost: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val presets = listOf(
        "proxy-tf-all-ws.bilivideo.com" to "网宿 CDN (默认)",
        "proxy-tf-all-tx.bilivideo.com" to "腾讯云 CDN",
        "proxy-tf-all-hw.bilivideo.com" to "华为云 CDN"
    )
    val presetIndex = presets.indexOfFirst { it.first == currentHost }
    val isPreset = presetIndex >= 0
    var selectedPresetIndex by rememberSaveable {
        mutableStateOf(if (isPreset) presetIndex else presets.size)
    }
    var customHost by rememberSaveable {
        mutableStateOf(if (isPreset) "" else currentHost)
    }
    var customHostError by rememberSaveable { mutableStateOf(false) }
    val customHostFocus = remember { FocusRequester() }

    fun submitSelection() {
        if (selectedPresetIndex in presets.indices) {
            onSelect(presets[selectedPresetIndex].first)
            return
        }
        val cleaned = BiliAcceleratorCore.cleanHost(customHost).substringBefore(':').lowercase()
        when {
            cleaned.isBlank() -> onSelect(presets.first().first)
            BiliAcceleratorCore.isVodHost(cleaned) -> onSelect(cleaned)
            else -> customHostError = true
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.label_proxy_host)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .verticalScroll(rememberScrollState())
            ) {
                presets.forEachIndexed { index, (host, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = (selectedPresetIndex == index),
                                role = Role.RadioButton,
                                onClick = { selectedPresetIndex = index }
                            )
                            .padding(vertical = 10.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = (selectedPresetIndex == index),
                            onClick = null
                        )
                        Column(modifier = Modifier.padding(start = 8.dp)) {
                            Text(text = label, fontSize = 14.sp)
                            Text(
                                text = host,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(
                            selected = (selectedPresetIndex == presets.size),
                            role = Role.RadioButton,
                            onClick = { selectedPresetIndex = presets.size }
                        )
                        .padding(vertical = 10.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = (selectedPresetIndex == presets.size),
                        onClick = null
                    )
                    Text(
                        text = stringResource(R.string.label_proxy_custom_host),
                        fontSize = 14.sp,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }

                if (selectedPresetIndex == presets.size) {
                    LaunchedEffect(customHostFocus) { customHostFocus.requestFocus() }
                    OutlinedTextField(
                        value = customHost,
                        onValueChange = {
                            customHost = it
                            customHostError = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                            .focusRequester(customHostFocus),
                        label = { Text(stringResource(R.string.label_proxy_custom_host)) },
                        placeholder = { Text("例: proxy-tf-all-ws.bilivideo.com", fontSize = 13.sp) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { submitSelection() }),
                        isError = customHostError,
                        supportingText = {
                            if (customHostError) {
                                Text("请输入官方 B 站媒体域名，不能使用 IP、localhost、私网或第三方域名。", fontSize = 12.sp)
                            }
                        }
                    )
                    Text(
                        text = "注意：自定义中继仍必须是官方 B 站媒体域名，并会收到包含签名参数的完整媒体 URL。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::submitSelection) {
                Text(stringResource(R.string.dialog_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
        shape = RoundedCornerShape(20.dp)
    )
}

private data class UposTestState(
    val response: UposProbeResponse? = null,
    val isTesting: Boolean = false,
    val error: IOException? = null
)

@Composable
private fun UposSpeedTestDialog(
    uposEntries: List<String>,
    uposValues: List<String>,
    currentTargetHost: String,
    onSelectTargetHost: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    var isTestingAll by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var testStates by remember {
        mutableStateOf(uposValues.associateWith { UposTestState() })
    }

    fun startSpeedTest() {
        if (isTestingAll) return
        testJob?.cancel()
        isTestingAll = true
        testStates = uposValues.associateWith { UposTestState(isTesting = true) }
        testJob = coroutineScope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    uposValues.map { host ->
                        async {
                            val state = try {
                                UposTestState(response = probeUposHost(host))
                            } catch (error: IOException) {
                                UposTestState(error = error)
                            }
                            host to state
                        }
                    }.awaitAll()
                }
                testStates = results.toMap()
            } finally {
                isTestingAll = false
            }
        }
    }

    LaunchedEffect(Unit) {
        startSpeedTest()
    }

    val sortedHosts = remember(testStates, uposValues) {
        uposValues.sortedWith(
            compareBy<String> { host ->
                val state = testStates[host]
                val status = state?.response?.statusCode ?: 0
                when {
                    status in 200..399 -> 0
                    state?.response != null -> 1
                    state?.isTesting == true -> 2
                    else -> 3
                }
            }.thenBy { host ->
                testStates[host]?.response?.latencyMs ?: Long.MAX_VALUE
            }
        )
    }

    val dark = isAcceleratorDarkTheme()

    AlertDialog(
        onDismissRequest = {
            testJob?.cancel()
            onDismiss()
        },
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = stringResource(R.string.speed_test_dialog_title), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                if (isTestingAll) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = if (isTestingAll) stringResource(R.string.speed_test_testing_desc) else stringResource(R.string.speed_test_done_desc),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )

                sortedHosts.forEach { host ->
                    val state = testStates[host] ?: UposTestState()
                    val isCurrent = host.equals(currentTargetHost, ignoreCase = true)
                    val displayName = io.github.jh_mmm.biliaccelerator.ui.dashboard.resolveUposDisplayName(
                        targetHost = host,
                        uposEntries = uposEntries,
                        uposValues = uposValues
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                onSelectTargetHost(host)
                            }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = displayName,
                                    fontSize = 14.sp,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                )
                                if (isCurrent) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.speed_test_current),
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                                            .padding(horizontal = 4.dp, vertical = 1.dp)
                                    )
                                }
                            }
                            Text(
                                text = host,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                            )
                        }

                        Spacer(Modifier.width(8.dp))

                        if (state.isTesting) {
                            Text(
                                text = stringResource(R.string.speed_test_testing),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (state.response != null) {
                            val response = state.response
                            val latency = response.latencyMs
                            val (badgeBg, badgeTextColor) = when {
                                response.statusCode !in 200..399 ->
                                    MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
                                latency < 80L -> (if (dark) Color(0xFF143320) else Color(0xFFE8F8F0)) to Color(0xFF2ECC71)
                                latency < 200L -> (if (dark) Color(0xFF112938) else Color(0xFFE3F2FD)) to Color(0xFF00AEEC)
                                latency < 400L -> (if (dark) Color(0xFF382E11) else Color(0xFFFFF8E1)) to Color(0xFFF39C12)
                                else -> (if (dark) Color(0xFF381818) else Color(0xFFFFEBEE)) to Color(0xFFE74C3C)
                            }

                            Text(
                                text = stringResource(R.string.speed_test_response, response.statusCode, latency),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = badgeTextColor,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(badgeBg)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        } else {
                            Text(
                                text = if (state.error is SocketTimeoutException) {
                                    stringResource(R.string.speed_test_connection_timeout)
                                } else {
                                    state.error?.message ?: stringResource(R.string.speed_test_timeout)
                                },
                                fontSize = 11.sp,
                                color = Color(0xFFE74C3C),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (dark) Color(0xFF381818) else Color(0xFFFFEBEE))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { startSpeedTest() },
                enabled = !isTestingAll
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.speed_test_retest))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dialog_close))
            }
        },
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
private fun McdnStrategyDialog(
    currentStrategy: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val normalizedStrategy = BiliAcceleratorCore.normalizeMcdnStrategy(currentStrategy)
    val strategies = listOf(
        "proxy-all" to ("中继代理全部 (默认推荐)" to "通过云厂商官方 CDN 中继所有 MCDN 节点"),
        "proxy-v1" to ("仅中继资源接口 (/v1/resource/)" to "仅对资源接口走中继代理，常规视频流直接转为主 UPOS 镜像")
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("MCDN 调度策略") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .verticalScroll(rememberScrollState())
            ) {
                strategies.forEach { (key, info) ->
                    val (label, desc) = info
                    val isSelected = key == normalizedStrategy
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { onSelect(key) }
                            )
                            .padding(vertical = 10.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = null
                        )
                        Column(modifier = Modifier.padding(start = 8.dp)) {
                            Text(text = label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text(
                                text = desc,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
        shape = RoundedCornerShape(20.dp)
    )
}
