package com.freelist.domain.repository

import com.freelist.common.Result
import com.freelist.domain.model.ContentCollection
import com.freelist.domain.model.InstalledPlugin
import com.freelist.domain.model.PlayableItem
import com.freelist.domain.model.PluginBookSource
import com.freelist.domain.model.RssFeed
import kotlinx.coroutines.flow.Flow

/**
 * 外部书源仓库：外置插件（ShunSources）与 RSS / OPML 订阅，供发现页与书源管理页共用。
 */
interface OtherSourcesRepository {

    fun observeFeeds(): Flow<List<RssFeed>>

    /** 添加单个 RSS / Atom 链接（立即抓取并入库） */
    suspend fun addFeed(url: String): Result<RssFeed>

    /** 导入 OPML 文件内容，返回成功导入的订阅数 */
    suspend fun importOpml(content: String): Result<Int>

    suspend fun removeFeed(id: String)

    /** 重新抓取某个订阅源 */
    suspend fun refreshFeed(id: String): Result<RssFeed>

    suspend fun feedDetail(feedId: String): ContentCollection?

    suspend fun feedItems(feedId: String): List<PlayableItem>

    // ---------------------------------------------------------------- JS 插件包（ShunSources）

    /** 已安装的插件包列表 */
    fun observePlugins(): Flow<List<InstalledPlugin>>

    /** 导入 ZIP 插件包（manifest.json + JS 脚本） */
    suspend fun importPluginZip(bytes: ByteArray, fallbackName: String? = null): Result<String>

    /** 从网址下载并导入 ZIP 插件包 */
    suspend fun importPluginUrl(url: String): Result<String>

    suspend fun removePlugin(pluginId: String)

    // ---------------------------------------------------------------- 发现页分类内容源

    /** 外置插件首屏：启用书源的热门分类首屏 */
    suspend fun hotPluginCollections(): List<ContentCollection>

    /** 外置插件搜索：并发搜索全部启用书源 */
    suspend fun searchPlugins(keyword: String): List<ContentCollection>

    /** 插件管理页：全部未移除书源（含启停与检测状态） */
    fun observePluginSources(): Flow<List<PluginBookSource>>
    suspend fun getPluginSources(): List<PluginBookSource>
    suspend fun checkPluginSource(sourceId: String): PluginBookSource
    fun setPluginSourceEnabled(sourceId: String, enabled: Boolean)
    fun setPluginSourcesEnabled(sourceIds: List<String>, enabled: Boolean)
    fun removePluginSource(sourceId: String)
    fun getPluginSlowThresholdMs(): Long
    fun setPluginSlowThresholdMs(ms: Long)

    /** RSS 订阅发现页首屏：已订阅播客合集 */
    suspend fun hotRssCollections(): List<ContentCollection>

    /** RSS 订阅内本地搜索（标题 / 作者 / 简介 / 单集标题） */
    suspend fun searchRss(keyword: String): List<ContentCollection>

    /** 解析插件章节的音频地址与请求头 */
    suspend fun resolveAudio(item: PlayableItem): ResolvedAudio?
}