package com.freelist.feature.profile.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddLink
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.freelist.domain.model.AccountPlatform
import com.freelist.domain.model.InstalledPlugin
import com.freelist.domain.model.PluginBookSource
import com.freelist.domain.model.PluginSourceHealth

/** 书源管理首页：内置资源 / 外置插件 / RSS 订阅 三个入口 */
@Composable
internal fun BookSourceHomeScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onOpenBuiltin: () -> Unit,
    onOpenPlugins: () -> Unit,
    onOpenRss: () -> Unit,
    contentViewModel: ContentManagementViewModel = hiltViewModel()
) {
    val contentState by contentViewModel.uiState.collectAsState()
    val loggedIn = listOfNotNull(
        state.ximalaya.takeIf { it.loggedIn }?.platform?.label,
        state.bilibili.takeIf { it.loggedIn }?.platform?.label
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        SettingsTopBar(title = "书源管理", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard {
                Column {
                    SettingsEntryRow(
                        icon = Icons.Outlined.Headphones,
                        title = "内置资源",
                        subtitle = if (loggedIn.isEmpty()) "喜马拉雅 · 哔哩哔哩（当前均未登录，可匿名浏览）"
                        else "喜马拉雅 · 哔哩哔哩（已登录 ${loggedIn.joinToString("、")}）",
                        onClick = onOpenBuiltin
                    )
                    SettingsDivider()
                    SettingsEntryRow(
                        icon = Icons.Outlined.Extension,
                        title = "插件管理",
                        subtitle = "外置插件包（兼容随身听书） · 书源启停与延迟/失效检测",
                        onClick = onOpenPlugins
                    )
                    SettingsDivider()
                    SettingsEntryRow(
                        icon = Icons.Outlined.RssFeed,
                        title = "RSS 订阅",
                        subtitle = if (contentState.feeds.isEmpty()) "添加 RSS 链接或导入 OPML 播客订阅"
                        else "已订阅 ${contentState.feeds.size} 个播客源",
                        onClick = onOpenRss
                    )
                }
            }
        }
    }
}

/** 内置资源：选择登录喜马拉雅 / 哔哩哔哩 */
@Composable
internal fun BuiltinSourceScreen(
    state: AccountUiState,
    onBack: () -> Unit,
    onOpenPlatform: (AccountPlatform) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsTopBar(title = "内置资源", onBack = onBack)
        SettingsSectionHeader(
            title = "平台账号",
            subtitle = "登录后可同步会员权益与账号内容；未登录也可使用公开推荐与搜索。"
        )
        AccountPlatform.entries.forEach { platform ->
            PlatformCard(
                account = state.stateOf(platform),
                onClick = { onOpenPlatform(platform) }
            )
        }
        SettingsSectionHeader(
            title = "发现页入口",
            subtitle = "发现页的「内置资源」聚合喜马拉雅与哔哩哔哩的推荐和搜索结果，也可通过子源筛选单独查看其中一个平台。"
        )
        Spacer(Modifier.height(12.dp))
    }
}

/** 外置插件：插件包导入/移除 + 书源启停、检测与治理 */
@Composable
internal fun PluginManagementScreen(
    onBack: () -> Unit,
    viewModel: ContentManagementViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    var urlInputOpen by rememberSaveable { mutableStateOf(false) }
    var pluginUrl by rememberSaveable { mutableStateOf("") }
    var sourceFilter by rememberSaveable { mutableStateOf("all") }
    var menuSourceId by remember { mutableStateOf<String?>(null) }
    var pendingRemoveSource by remember { mutableStateOf<PluginBookSource?>(null) }
    var pendingRemovePlugin by remember { mutableStateOf<InstalledPlugin?>(null) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var showThresholdDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.consumeMessage()
        viewModel.loadPluginSources()
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importPluginFile(uri)
    }

    val sources = state.pluginSources
    val failedSources = sources.filter { it.health == PluginSourceHealth.FAILED }
    val slowSources = sources.filter { it.health == PluginSourceHealth.SLOW }
    val healthyCount = sources.count { it.health == PluginSourceHealth.HEALTHY }
    val uncheckedCount = sources.count { it.health == PluginSourceHealth.UNCHECKED }
    val filteredSources = when (sourceFilter) {
        "failed" -> failedSources
        "slow" -> slowSources
        "disabled" -> sources.filterNot { it.enabled }
        "healthy" -> sources.filter { it.health == PluginSourceHealth.HEALTHY }
        "unchecked" -> sources.filter { it.health == PluginSourceHealth.UNCHECKED }
        else -> sources
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        SettingsTopBar(title = "插件管理", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                SettingsCard {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "外置插件包",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "兼容随身听书 ShunSources ZIP 插件包（含 manifest.json 与 JS 脚本），可从本地文件或网址导入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { filePicker.launch(arrayOf("*/*")) },
                                enabled = !state.isBusy,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            ) {
                                Text("文件导入", fontSize = 14.sp, maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { urlInputOpen = !urlInputOpen },
                                enabled = !state.isBusy,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            ) {
                                Text(if (urlInputOpen) "收起输入" else "网址导入", fontSize = 14.sp, maxLines = 1)
                            }
                        }
                        if (urlInputOpen) {
                            OutlinedTextField(
                                value = pluginUrl,
                                onValueChange = { pluginUrl = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("插件 ZIP 下载网址") },
                                placeholder = { Text("https://.../Sources.zip") }
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        viewModel.importPluginUrl(pluginUrl.trim())
                                        pluginUrl = ""
                                        urlInputOpen = false
                                    },
                                    enabled = !state.isBusy && pluginUrl.isNotBlank(),
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                ) {
                                    Text("确认导入", fontSize = 14.sp, maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = { urlInputOpen = false },
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                ) {
                                    Text("取消", fontSize = 14.sp, maxLines = 1)
                                }
                            }
                        }
                        if (state.plugins.isNotEmpty()) {
                            state.plugins.forEach { plugin ->
                                SettingsDivider()
                                ListItem(
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    headlineContent = {
                                        Text(
                                            text = "${plugin.name} v${plugin.version}",
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = "${plugin.sourceCount} 个书源 · 已启用 ${sources.count { it.enabled }} 个",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    },
                                    trailingContent = {
                                        IconButton(
                                            onClick = { pendingRemovePlugin = plugin },
                                            enabled = !state.isBusy
                                        ) {
                                            Icon(
                                                Icons.Outlined.DeleteOutline,
                                                contentDescription = "删除插件${plugin.name}",
                                                tint = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }
                                )
                            }
                        } else {
                            Text(
                                text = "尚未导入插件包",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            item {
                SettingsMessageBanner(message = state.message, isError = state.isError)
            }

            item {
                SettingsSectionHeader(
                    title = "听书源（${sources.size}）",
                    subtitle = "正常 $healthyCount · 高延迟 ${slowSources.size} · 失效 ${failedSources.size} · 停用 ${sources.count { !it.enabled }}"
                )
            }

            if (sources.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // 第一行：功能操作（与第二行 chips 同字号、同高度，四个按钮等宽一行排开）
                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = viewModel::checkAllPluginSources,
                                    enabled = !state.isCheckingSources,
                                    modifier = Modifier.weight(1f).height(32.dp),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp)
                                ) {
                                    Text(if (state.isCheckingSources) "检测中" else "检测全部", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    onClick = { viewModel.disablePluginSources(failedSources.map { it.id }) },
                                    enabled = !state.isCheckingSources && failedSources.isNotEmpty(),
                                    modifier = Modifier.weight(1f).height(32.dp),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp)
                                ) {
                                    Text("停用失效", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    onClick = { viewModel.disablePluginSources(slowSources.map { it.id }) },
                                    enabled = !state.isCheckingSources && slowSources.isNotEmpty(),
                                    modifier = Modifier.weight(1f).height(32.dp),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp)
                                ) {
                                    Text("停用高延迟", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    onClick = { showBatchDeleteConfirm = true },
                                    enabled = state.selectedSourceIds.isNotEmpty() && !state.isCheckingSources,
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = if (state.selectedSourceIds.isNotEmpty()) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    modifier = Modifier.weight(1f).height(32.dp),
                                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp)
                                ) {
                                    Text("删除所选", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                }
                            }
                        }

                        // 第二行：书源分类筛选 + 高延迟阈值自定义
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SourceFilterChip(label = "全部 ${sources.size}", selected = sourceFilter == "all") { sourceFilter = "all" }
                            SourceFilterChip(label = "正常 $healthyCount", selected = sourceFilter == "healthy") { sourceFilter = "healthy" }
                            SourceFilterChip(label = "失效 ${failedSources.size}", selected = sourceFilter == "failed") { sourceFilter = "failed" }
                            SourceFilterChip(label = "高延迟 ${slowSources.size}", selected = sourceFilter == "slow") { sourceFilter = "slow" }
                            SourceFilterChip(label = "已停用 ${sources.count { !it.enabled }}", selected = sourceFilter == "disabled") { sourceFilter = "disabled" }
                            SourceFilterChip(label = "未检测 $uncheckedCount", selected = sourceFilter == "unchecked") { sourceFilter = "unchecked" }
                            val thresholdSec = state.slowThresholdMs / 1000.0
                            val thresholdLabel = if (state.slowThresholdMs % 1000L == 0L) "${(thresholdSec.toInt())}s" else String.format(java.util.Locale.US, "%.1fs", thresholdSec)
                            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
                                OutlinedButton(
                                    onClick = { showThresholdDialog = true },
                                    modifier = Modifier.height(32.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("阈值 $thresholdLabel", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "已选 ${state.selectedSourceIds.size} 项",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1
                            )
                            TextButton(onClick = { viewModel.selectAllSources(filteredSources.map { it.id }) }) {
                                Text("全选", fontSize = 12.sp, maxLines = 1)
                            }
                            TextButton(
                                onClick = { viewModel.clearSourceSelection() },
                                enabled = state.selectedSourceIds.isNotEmpty()
                            ) {
                                Text("取消选择", fontSize = 12.sp, maxLines = 1)
                            }
                        }
                    }
                }
            }

            if (sources.isEmpty()) {
                item {
                    SettingsCard {
                        Box(modifier = Modifier.padding(20.dp)) {
                            Text(
                                text = "导入插件包后，这里会列出包内全部听书源，可逐个启用/停用或检测连通与延迟。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else if (filteredSources.isEmpty()) {
                item {
                    Text(
                        text = "当前筛选条件下没有书源",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
                    )
                }
            } else {
                item {
                    SettingsCard {
                        Column {
                            filteredSources.forEachIndexed { index, source ->
                                if (index > 0) SettingsDivider()
                                PluginSourceRow(
                                    source = source,
                                    selected = source.id in state.selectedSourceIds,
                                    onToggleSelect = { viewModel.toggleSourceSelected(source.id) },
                                    menuExpanded = menuSourceId == source.id,
                                    onMenuExpandedChange = { open -> menuSourceId = if (open) source.id else null },
                                    onEnabledChange = { enabled -> viewModel.setPluginSourceEnabled(source.id, enabled) },
                                    onCheck = { viewModel.checkPluginSource(source.id) },
                                    onRemoveRequest = { pendingRemoveSource = source }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showBatchDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text("删除所选书源") },
            text = { Text("确定移除选中的 ${state.selectedSourceIds.size} 个书源吗？重新导入插件包即可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeSelectedPluginSources()
                    showBatchDeleteConfirm = false
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false }) { Text("取消") }
            }
        )
    }

    if (showThresholdDialog) {
        var inputSec by remember(state.slowThresholdMs) {
            val cur = state.slowThresholdMs / 1000.0
            mutableStateOf(if (state.slowThresholdMs % 1000L == 0L) (cur.toInt()).toString() else cur.toString())
        }
        AlertDialog(
            onDismissRequest = { showThresholdDialog = false },
            title = { Text("高延迟判定阈值") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "响应时间超过该秒数记为高延迟（0.5–60 秒），调整后已检测书源立即按新阈值重新归类。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = inputSec,
                        onValueChange = { inputSec = it.filter { ch -> ch.isDigit() || ch == '.' }.take(6) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        suffix = { Text("秒") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(1.0, 3.0, 5.0, 8.0, 10.0).forEach { preset ->
                            SourceFilterChip(
                                label = if (preset % 1.0 == 0.0) "${preset.toInt()}秒" else "${preset}秒",
                                selected = inputSec.toDoubleOrNull() == preset
                            ) { inputSec = if (preset % 1.0 == 0.0) preset.toInt().toString() else preset.toString() }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val v = inputSec.toDoubleOrNull() ?: 3.0
                    viewModel.setSlowThresholdSeconds(v)
                    showThresholdDialog = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showThresholdDialog = false }) { Text("取消") }
            }
        )
    }

    pendingRemovePlugin?.let { plugin ->
        AlertDialog(
            onDismissRequest = { pendingRemovePlugin = null },
            title = { Text("移除插件包") },
            text = { Text("确定移除「${plugin.name}」及其包含的 ${plugin.sourceCount} 个书源吗？") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removePlugin(plugin)
                    pendingRemovePlugin = null
                }) { Text("移除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemovePlugin = null }) { Text("取消") }
            }
        )
    }

    pendingRemoveSource?.let { source ->
        AlertDialog(
            onDismissRequest = { pendingRemoveSource = null },
            title = { Text("移除书源") },
            text = { Text("确定从列表中移除书源「${source.name}」吗？重新导入插件包即可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removePluginSource(source.id)
                    pendingRemoveSource = null
                }) { Text("移除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoveSource = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SourceFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
        FilterChip(
            selected = selected,
            onClick = onClick,
            label = { Text(label, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, softWrap = false) },
            modifier = Modifier.height(32.dp)
        )
    }
}

@Composable
private fun PluginSourceRow(
    source: PluginBookSource,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onCheck: () -> Unit,
    onRemoveRequest: () -> Unit
) {
    val isChecking = source.health == PluginSourceHealth.CHECKING
    val statusText = when (source.health) {
        PluginSourceHealth.CHECKING -> "检测中…"
        PluginSourceHealth.UNCHECKED -> "未检测"
        PluginSourceHealth.HEALTHY -> "可用 · ${source.latencyMs ?: 0}ms"
        PluginSourceHealth.SLOW -> "高延迟 · %.1fs".format((source.latencyMs ?: 0L) / 1000f)
        PluginSourceHealth.FAILED -> "失效 · ${source.message ?: "连接失败"}"
    }
    val statusColor = when (source.health) {
        PluginSourceHealth.SLOW -> MaterialTheme.colorScheme.tertiary
        PluginSourceHealth.FAILED -> MaterialTheme.colorScheme.error
        PluginSourceHealth.HEALTHY -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    ListItem(
        modifier = Modifier.clickable(onClick = onToggleSelect),
        colors = ListItemDefaults.colors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f) else Color.Transparent
        ),
        leadingContent = {
            Checkbox(checked = selected, onCheckedChange = { onToggleSelect() })
        },
        headlineContent = {
            Text(
                text = source.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = if (source.enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = source.capabilityTags,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = source.enabled,
                    onCheckedChange = onEnabledChange
                )
                Box {
                    IconButton(onClick = { onMenuExpandedChange(true) }) {
                        Icon(Icons.Outlined.MoreVert, contentDescription = "${source.name} 更多操作")
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { onMenuExpandedChange(false) }
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (isChecking) "检测中…" else "检测此书源") },
                            enabled = !isChecking,
                            onClick = {
                                onMenuExpandedChange(false)
                                onCheck()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("移除此书源") },
                            onClick = {
                                onMenuExpandedChange(false)
                                onRemoveRequest()
                            }
                        )
                    }
                }
            }
        }
    )
}

/** RSS 订阅：添加 RSS 链接 / 导入 OPML / 管理已订阅播客 */
@Composable
internal fun RssSubscriptionScreen(
    onBack: () -> Unit,
    onOpenFeed: (String) -> Unit = {},
    viewModel: ContentManagementViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    var rssUrl by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) { viewModel.consumeMessage() }

    val opmlPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importOpmlFile(uri)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        SettingsTopBar(title = "RSS 订阅", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                SettingsCard {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "订阅播客 / RSS",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "支持小宇宙、网易云、喜马拉雅、荔枝、Apple 播客分享链接与 RSS",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = rssUrl,
                            onValueChange = { rssUrl = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("播客分享链接 / RSS", maxLines = 1) },
                            placeholder = { Text("粘贴分享链接或 RSS 地址", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    viewModel.addFeed(rssUrl.trim())
                                    rssUrl = ""
                                },
                                enabled = !state.isBusy && rssUrl.isNotBlank(),
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            ) {
                                Text(if (state.isBusy) "订阅中…" else "添加订阅", fontSize = 14.sp, maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { opmlPicker.launch(arrayOf("*/*")) },
                                enabled = !state.isBusy,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            ) {
                                Text("导入 OPML", fontSize = 14.sp, maxLines = 1)
                            }
                        }
                    }
                }
            }

            item {
                SettingsSectionHeader(
                    title = "已订阅内容源（${state.feeds.size}）",
                    subtitle = "点击条目查看节目详情与单集列表，确认是否保留。"
                )
            }

            if (state.feeds.isEmpty()) {
                item {
                    Text(
                        text = "暂无 RSS 订阅，可在上方添加 RSS 链接或导入 OPML 文件。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                    )
                }
            } else {
                item {
                    SettingsCard {
                        Column {
                            state.feeds.forEachIndexed { index, feed ->
                                if (index > 0) SettingsDivider()
                                ListItem(
                                    modifier = Modifier.clickable { onOpenFeed(feed.id) },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    leadingContent = { SettingsIconBubble(icon = Icons.Outlined.RssFeed) },
                                    headlineContent = {
                                        Text(
                                            text = feed.title,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    supportingContent = {
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = "${feed.itemCount} 集" + (feed.author?.let { " · $it" } ?: ""),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = when {
                                                    feed.url.startsWith("lizhirss://") -> "荔枝公开声音源"
                                                    feed.url.startsWith("ncmrss://") -> "网易云播客源"
                                                    feed.url.startsWith("xyzrss://") -> "小宇宙公开播客源"
                                                    else -> feed.url
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    },
                                    trailingContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            IconButton(
                                                onClick = { viewModel.refreshFeed(feed.id) },
                                                enabled = !state.isBusy
                                            ) {
                                                Icon(Icons.Outlined.Refresh, contentDescription = "刷新${feed.title}")
                                            }
                                            IconButton(
                                                onClick = { viewModel.removeFeed(feed) },
                                                enabled = !state.isBusy
                                            ) {
                                                Icon(
                                                    Icons.Outlined.DeleteOutline,
                                                    contentDescription = "移除${feed.title}",
                                                    tint = MaterialTheme.colorScheme.error
                                                )
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
