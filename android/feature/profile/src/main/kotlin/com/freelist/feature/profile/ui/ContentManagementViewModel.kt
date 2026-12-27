package com.freelist.feature.profile.ui

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import com.freelist.common.Result
import com.freelist.common.displayMessage
import com.freelist.domain.model.DownloadStatus
import com.freelist.domain.model.InstalledPlugin
import com.freelist.domain.model.PluginBookSource
import com.freelist.domain.model.PluginSourceHealth
import com.freelist.domain.model.RssFeed
import com.freelist.domain.repository.AppSettingsRepository
import com.freelist.domain.repository.DownloadRepository
import com.freelist.domain.repository.OtherSourcesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject

data class ContentManagementUiState(
    val feeds: List<RssFeed> = emptyList(),
    val plugins: List<InstalledPlugin> = emptyList(),
    val pluginSources: List<PluginBookSource> = emptyList(),
    val isCheckingSources: Boolean = false,
    val slowThresholdMs: Long = 3_000L,
    val selectedSourceIds: Set<String> = emptySet(),
    val isBusy: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
    /** 已下载内容占用（字节）与已完成集数 */
    val cacheBytes: Long = 0L,
    val cacheCount: Int = 0,
    /** 最大缓存上限（MB，0 表示不限制） */
    val maxCacheMb: Long = 2048L
)

@HiltViewModel
class ContentManagementViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val otherSourcesRepository: OtherSourcesRepository,
    private val downloadRepository: DownloadRepository,
    private val appSettingsRepository: AppSettingsRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(ContentManagementUiState())
    val uiState: StateFlow<ContentManagementUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            otherSourcesRepository.observeFeeds().collect { feeds ->
                _uiState.update { it.copy(feeds = feeds) }
            }
        }
        viewModelScope.launch {
            otherSourcesRepository.observePlugins().collect { plugins ->
                _uiState.update { it.copy(plugins = plugins) }
            }
        }
        viewModelScope.launch {
            otherSourcesRepository.observePluginSources().collect { sources ->
                val ids = sources.map { it.id }.toSet()
                _uiState.update { state -> state.copy(pluginSources = sources, selectedSourceIds = state.selectedSourceIds.intersect(ids)) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val threshold = runCatching { otherSourcesRepository.getPluginSlowThresholdMs() }.getOrDefault(3_000L)
            _uiState.update { it.copy(slowThresholdMs = threshold) }
            otherSourcesRepository.getPluginSources()
        }
        viewModelScope.launch {
            downloadRepository.observeAllDownloads().collect { downloads ->
                val completed = downloads.filter { it.status == DownloadStatus.COMPLETED }
                _uiState.update {
                    it.copy(
                        cacheBytes = completed.sumOf { info -> info.sizeBytes.coerceAtLeast(0L) },
                        cacheCount = completed.size
                    )
                }
            }
        }
        viewModelScope.launch {
            appSettingsRepository.maxCacheSizeMb.collect { limit ->
                _uiState.update { it.copy(maxCacheMb = limit) }
            }
        }
    }

    /** 设置最大缓存上限（MB，0 表示不限制），立即按新上限清理最早的预缓存内容 */
    fun setMaxCacheMb(mb: Long) {
        val normalized = mb.coerceAtLeast(0L)
        val previous = _uiState.value.maxCacheMb
        // 先同步刷新选中态，保证点击后立即有反馈，不依赖 DataStore 异步回写
        _uiState.update { it.copy(maxCacheMb = normalized, message = null, isError = false) }
        viewModelScope.launch {
            runCatching {
                appSettingsRepository.setMaxCacheSizeMb(normalized)
                downloadRepository.enforceCacheLimit()
            }.onSuccess {
                val label = if (normalized <= 0L) "不限制"
                else if (normalized >= 1024L && normalized % 1024L == 0L) "${normalized / 1024} GB"
                else "${normalized} MB"
                _uiState.update { it.copy(maxCacheMb = normalized, message = "最大缓存已设为 $label", isError = false) }
            }.onFailure {
                _uiState.update {
                    it.copy(maxCacheMb = previous, message = "设置缓存上限失败", isError = true)
                }
            }
        }
    }

    /** 清理全部已下载缓存 */
    fun clearCache() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            runCatching { downloadRepository.clearAllDownloads() }
                .onSuccess {
                    _uiState.update {
                        it.copy(isBusy = false, message = "已清理缓存", isError = false)
                    }
                }
                .onFailure { t ->
                    _uiState.update {
                        it.copy(isBusy = false, message = t.message ?: "清理缓存失败", isError = true)
                    }
                }
        }
    }

    fun consumeMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private fun showMessage(message: String, isError: Boolean) {
        _uiState.update { it.copy(message = message, isError = isError) }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(isBusy = false, message = message, isError = true) }
    }

    fun addFeed(url: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, message = null, isError = false) }
            when (val result = otherSourcesRepository.addFeed(url)) {
                is Result.Success -> _uiState.update {
                    it.copy(isBusy = false, message = "已添加「${result.data.title}」，共 ${result.data.itemCount} 集", isError = false)
                }

                is Result.Failure -> _uiState.update {
                    it.copy(isBusy = false, message = result.error.displayMessage(), isError = true)
                }
            }
        }
    }

    fun importOpml(content: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, message = null, isError = false) }
            when (val result = otherSourcesRepository.importOpml(content)) {
                is Result.Success -> _uiState.update {
                    it.copy(isBusy = false, message = "OPML 导入完成：成功导入 ${result.data} 个订阅源", isError = false)
                }

                is Result.Failure -> _uiState.update {
                    it.copy(isBusy = false, message = result.error.displayMessage(), isError = true)
                }
            }
        }
    }

    fun importPluginFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isBusy = true, message = null, isError = false) }
            try {
                val resolver = context.contentResolver
                val displayName = resolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
                }
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("无法打开所选文件")
                if (bytes.size > 12 * 1024 * 1024) {
                    _uiState.update { it.copy(isBusy = false, message = "插件包不能超过 12MB", isError = true) }
                    return@launch
                }
                val fallback = displayName ?: uri.lastPathSegment?.substringAfterLast('/')
                when (val result = otherSourcesRepository.importPluginZip(bytes, fallback)) {
                    is Result.Success -> _uiState.update { it.copy(isBusy = false, message = result.data, isError = false) }
                    is Result.Failure -> _uiState.update { it.copy(isBusy = false, message = result.error.displayMessage(), isError = true) }
                }
            } catch (t: Throwable) {
                _uiState.update { it.copy(isBusy = false, message = "读取插件文件失败：${t.message ?: "文件不可访问"}", isError = true) }
            }
        }
    }

    fun importOpmlFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isBusy = true, message = null, isError = false) }
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("无法打开所选文件")
                if (bytes.size > 4 * 1024 * 1024) {
                    _uiState.update { it.copy(isBusy = false, message = "OPML 文件过大", isError = true) }
                    return@launch
                }
                when (val result = otherSourcesRepository.importOpml(String(bytes, Charsets.UTF_8))) {
                    is Result.Success -> _uiState.update { it.copy(isBusy = false, message = "OPML 导入完成：成功导入 ${result.data} 个订阅源", isError = false) }
                    is Result.Failure -> _uiState.update { it.copy(isBusy = false, message = result.error.displayMessage(), isError = true) }
                }
            } catch (t: Throwable) {
                _uiState.update { it.copy(isBusy = false, message = "读取 OPML 失败：${t.message ?: "文件不可访问"}", isError = true) }
            }
        }
    }

    fun importPluginBytes(bytes: ByteArray, fallbackName: String?) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, message = null, isError = false) }
            when (val result = otherSourcesRepository.importPluginZip(bytes, fallbackName)) {
                is Result.Success -> _uiState.update {
                    it.copy(isBusy = false, message = result.data, isError = false)
                }

                is Result.Failure -> _uiState.update {
                    it.copy(isBusy = false, message = result.error.displayMessage(), isError = true)
                }
            }
        }
    }

    /** 通过网址下载并导入 ZIP 插件包 */
    fun importPluginUrl(url: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, message = null, isError = false) }
            when (val result = otherSourcesRepository.importPluginUrl(url)) {
                is Result.Success -> _uiState.update {
                    it.copy(isBusy = false, message = result.data, isError = false)
                }

                is Result.Failure -> _uiState.update {
                    it.copy(isBusy = false, message = result.error.displayMessage(), isError = true)
                }
            }
        }
    }

    fun removePlugin(plugin: InstalledPlugin) {
        viewModelScope.launch {
            otherSourcesRepository.removePlugin(plugin.id)
            _uiState.update { it.copy(message = "已移除插件「${plugin.name}」", isError = false) }
        }
    }

    fun loadPluginSources() {
        viewModelScope.launch(Dispatchers.IO) {
            otherSourcesRepository.getPluginSources()
        }
    }

    fun setPluginSourceEnabled(sourceId: String, enabled: Boolean) {
        otherSourcesRepository.setPluginSourceEnabled(sourceId, enabled)
    }

    fun disablePluginSources(sourceIds: List<String>) {
        if (sourceIds.isEmpty()) return
        otherSourcesRepository.setPluginSourcesEnabled(sourceIds, false)
        showMessage("已停用 ${sourceIds.size} 个书源", isError = false)
    }

    fun removePluginSource(sourceId: String) {
        otherSourcesRepository.removePluginSource(sourceId)
        showMessage("已移除该书源；重新导入插件包可恢复", isError = false)
    }

    fun checkPluginSource(sourceId: String) {
        if (_uiState.value.pluginSources.firstOrNull { it.id == sourceId }?.health == PluginSourceHealth.CHECKING) return
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { otherSourcesRepository.checkPluginSource(sourceId) }
            result.exceptionOrNull()?.let { showMessage("检测失败：${it.message}", isError = true) }
        }
    }

    fun setSlowThresholdSeconds(seconds: Double) {
        if (!seconds.isFinite()) return
        val ms = (seconds * 1000.0).toLong().coerceIn(500L, 60_000L)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { otherSourcesRepository.setPluginSlowThresholdMs(ms) }
                .onSuccess {
                    val label = if (ms % 1000L == 0L) "${ms / 1000} 秒" else String.format(java.util.Locale.US, "%.1f 秒", ms / 1000.0)
                    _uiState.update { it.copy(slowThresholdMs = ms, message = "高延迟阈值已设为 $label", isError = false) }
                }
                .onFailure { _uiState.update { it.copy(message = "设置阈值失败", isError = true) } }
        }
    }

    fun toggleSourceSelected(sourceId: String) {
        _uiState.update {
            val next = if (sourceId in it.selectedSourceIds) it.selectedSourceIds - sourceId else it.selectedSourceIds + sourceId
            it.copy(selectedSourceIds = next)
        }
    }

    fun selectAllSources(sourceIds: List<String>) {
        _uiState.update { it.copy(selectedSourceIds = it.selectedSourceIds + sourceIds) }
    }

    fun clearSourceSelection() {
        _uiState.update { it.copy(selectedSourceIds = emptySet()) }
    }

    fun removeSelectedPluginSources() {
        removePluginSources(_uiState.value.selectedSourceIds.toList())
    }

    fun removePluginSources(sourceIds: List<String>) {
        val targets = sourceIds.distinct()
        if (targets.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            targets.forEach { runCatching { otherSourcesRepository.removePluginSource(it) } }
            _uiState.update { it.copy(selectedSourceIds = it.selectedSourceIds - targets.toSet()) }
            showMessage("已移除 ${targets.size} 个书源；重新导入插件包可恢复", isError = false)
        }
    }

    fun checkAllPluginSources() {
        if (_uiState.value.isCheckingSources) return
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isCheckingSources = true, message = null) }
            val sources = otherSourcesRepository.getPluginSources()
            if (sources.isEmpty()) {
                _uiState.update { it.copy(isCheckingSources = false) }
                showMessage("请先从文件或网址导入插件", isError = true)
                return@launch
            }
            val semaphore = Semaphore(5)
            coroutineScope {
                sources.map { source ->
                    async {
                        semaphore.withPermit {
                            runCatching { otherSourcesRepository.checkPluginSource(source.id) }
                        }
                    }
                }.awaitAll()
            }
            val latest = otherSourcesRepository.getPluginSources()
            val healthy = latest.count { it.health == PluginSourceHealth.HEALTHY }
            val slow = latest.count { it.health == PluginSourceHealth.SLOW }
            val failed = latest.count { it.health == PluginSourceHealth.FAILED }
            _uiState.update { it.copy(isCheckingSources = false) }
            showMessage(
                "检测完成：正常 $healthy · 高延迟 $slow · 失效 $failed",
                isError = failed > 0 && healthy == 0
            )
        }
    }

    fun refreshFeed(id: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, message = null, isError = false) }
            when (val result = otherSourcesRepository.refreshFeed(id)) {
                is Result.Success -> _uiState.update {
                    it.copy(isBusy = false, message = "已刷新「${result.data.title}」，共 ${result.data.itemCount} 集", isError = false)
                }

                is Result.Failure -> _uiState.update {
                    it.copy(isBusy = false, message = result.error.displayMessage(), isError = true)
                }
            }
        }
    }

    fun removeFeed(feed: RssFeed) {
        viewModelScope.launch {
            otherSourcesRepository.removeFeed(feed.id)
            _uiState.update { it.copy(message = "已移除「${feed.title}」", isError = false) }
        }
    }
}
