package com.freelist.feature.profile.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.platform.LocalContext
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
    val context = LocalContext.current
    var urlInputOpen by rememberSaveable { mutableStateOf(false) }
    var pluginUrl by rememberSaveable { mutableStateOf("") }
    var sourceFilter by rememberSaveable { mutableStateOf("all") }
    var menuSourceId by remember { mutableStateOf<String?>(null) }
    var pendingRemoveSource by remember { mutableStateOf<PluginBookSource?>(null) }
    var pendingRemovePlugin by remember { mutableStateOf<InstalledPlugin?>(null) }

    LaunchedEffect(Unit) {
        viewModel.consumeMessage()
        viewModel.loadPluginSources()
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching {
            val resolver = context.contentResolver
            val name = resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
                }
            val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching
            viewModel.importPluginBytes(bytes, name ?: uri.lastPathSegment?.substringAfterLast('/'))
        }.onFailure {
            viewModel.reportError("读取所选插件文件失败，请确认文件可访问")
        }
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { filePicker.launch(arrayOf("*/*")) },
                                enabled = !state.isBusy
                            ) {
                                Text("从文件导入")
                            }
                            OutlinedButton(
                                onClick = { urlInputOpen = !urlInputOpen },
                                enabled = !state.isBusy
                            ) {
                                Text(if (urlInputOpen) "收起网址输入" else "从网址导入")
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
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        viewModel.importPluginUrl(pluginUrl.trim())
                                        pluginUrl = ""
                                        urlInputOpen = false
                                    },
                                    enabled = !state.isBusy && pluginUrl.isNotBlank()
                                ) {
                                    Text("导入网址插件")
                                }
                                TextButton(onClick = { urlInputOpen = false }) {
                                    Text("取消")
                                }
                            }
                        }
                        if (state.plugins.isNotEmpty()) {
                            state.plugins.forEach { plugin ->
                                SettingsDivider()
                                ListItem(
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                                    headlineContent = {
                                        Text(
                                            text = "${plugin.name} v${plugin.version}",
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = "${plugin.sourceCount} 个书源 · 已启用 ${plugin.enabledSourceCount} 个",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    },
                                    trailingContent = {
                                        IconButton(
                                            onClick = { pendingRemovePlugin = plugin },
                                            enabled = !state.isBusy
                                        ) {
                                            Icon(
                                                Icons.Outlined.DeleteOutline,
                                                contentDescription = "移除插件 ${plugin.name}",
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
                    subtitle = "正常 $healthyCount · 高延迟 ${slowSources.size} · 失效 ${failedSources.size} · 未检测 $uncheckedCount · 停用 ${sources.count { !it.enabled }}。检测超过 3 秒记为高延迟。"
                )
            }

            if (sources.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = viewModel::checkAllPluginSources,
                                enabled = !state.isCheckingSources
                            ) {
                                if (state.isCheckingSources) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.size(8.dp))
                                    Text("检测中…")
                                } else {
                                    Text("检测全部")
                                }
                            }
                            OutlinedButton(
                                onClick = { viewModel.disablePluginSources(failedSources.map { it.id }) },
                                enabled = !state.isCheckingSources && failedSources.isNotEmpty()
                            ) {
                                Text("停用失效 (${failedSources.size})")
                            }
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.disablePluginSources(slowSources.map { it.id }) },
                                enabled = !state.isCheckingSources && slowSources.isNotEmpty()
                            ) {
                                Text("停用高延迟 (${slowSources.size})")
                            }
                            FilterChip(
                                selected = sourceFilter == "all",
                                onClick = { sourceFilter = "all" },
                                label = { Text("全部 ${sources.size}", fontSize = 13.sp) }
                            )
                            FilterChip(
                                selected = sourceFilter == "failed",
                                onClick = { sourceFilter = "failed" },
                                label = { Text("失效 ${failedSources.size}", fontSize = 13.sp) }
                            )
                            FilterChip(
                                selected = sourceFilter == "slow",
                                onClick = { sourceFilter = "slow" },
                                label = { Text("高延迟 ${slowSources.size}", fontSize = 13.sp) }
                            )
                            FilterChip(
                                selected = sourceFilter == "disabled",
                                onClick = { sourceFilter = "disabled" },
                                label = { Text("已停用 ${sources.count { !it.enabled }}", fontSize = 13.sp) }
                            )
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
private fun PluginSourceRow(
    source: PluginBookSource,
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
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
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
                    maxLines = 2,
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
    viewModel: ContentManagementViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var rssUrl by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) { viewModel.consumeMessage() }

    val opmlPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalArgumentException("无法读取所选文件")
            viewModel.importOpml(String(bytes, Charsets.UTF_8))
        }.onFailure {
            viewModel.reportError("读取所选 OPML 文件失败，请确认文件为文本格式且可访问")
        }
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
                            text = "添加播客订阅",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        OutlinedTextField(
                            value = rssUrl,
                            onValueChange = { rssUrl = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("RSS / Atom 链接") }
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    viewModel.addFeed(rssUrl.trim())
                                    rssUrl = ""
                                },
                                enabled = !state.isBusy && rssUrl.isNotBlank()
                            ) {
                                Text("订阅 RSS")
                            }
                            OutlinedButton(
                                onClick = { opmlPicker.launch(arrayOf("*/*")) },
                                enabled = !state.isBusy
                            ) {
                                Text("导入 OPML")
                            }
                        }
                    }
                }
            }

            item {
                SettingsMessageBanner(message = state.message, isError = state.isError)
            }

            item {
                SettingsSectionHeader(
                    title = "已订阅内容源（${state.feeds.size}）",
                    subtitle = "已订阅播客会显示在发现页「RSS 订阅」来源中，下拉即可刷新订阅内容。"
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
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    leadingContent = { SettingsIconBubble(icon = Icons.Outlined.AddLink) },
                                    headlineContent = {
                                        Text(
                                            text = feed.title,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 2,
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
                                                text = feed.url,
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
