package com.freelist.data.other

import com.freelist.common.AppError
import com.freelist.common.Result
import com.freelist.common.displayMessage
import com.freelist.database.dao.RssDao
import com.freelist.database.entity.RssFeedEntity
import com.freelist.database.entity.RssItemEntity
import com.freelist.data.plugin.PluginBook
import com.freelist.data.plugin.PluginManager
import com.freelist.data.plugin.jsErrorMessage
import com.freelist.domain.model.ContentCollection
import com.freelist.domain.model.InstalledPlugin
import com.freelist.domain.model.PlatformRef
import com.freelist.domain.model.PlayableItem
import com.freelist.domain.model.PluginBookSource
import com.freelist.domain.model.RssFeed
import com.freelist.domain.model.SourceType
import com.freelist.domain.repository.OtherSourcesRepository
import com.freelist.domain.repository.ResolvedAudio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OtherSourcesRepositoryImpl @Inject constructor(
    private val rssDao: RssDao,
    private val client: OkHttpClient,
    private val json: Json,
    private val pluginManager: PluginManager
) : OtherSourcesRepository {

    private val shareLinkResolver = ShareLinkResolver(client)
    private val pluginBookCache = ConcurrentHashMap<String, PluginBook>()

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pluginDetailLock = Any()
    private val metaDetailCache = LinkedHashMap<String, Pair<Long, com.freelist.data.plugin.PluginBookDetail>>()
    private val episodeDetailCache = LinkedHashMap<String, Pair<Long, com.freelist.data.plugin.PluginBookDetail>>()
    private val episodeInFlight = HashMap<String, CompletableDeferred<com.freelist.data.plugin.PluginBookDetail>>()

    /** 非分集详情缓存：短时复用，避免重复进入详情时重复联网 */
    private suspend fun cachedPluginMeta(
        pluginKey: String,
        sourceId: String,
        bookUrl: String
    ): com.freelist.data.plugin.PluginBookDetail? {
        synchronized(pluginDetailLock) {
            val hit = metaDetailCache[pluginKey]
            if (hit != null && System.currentTimeMillis() - hit.first < PLUGIN_DETAIL_TTL_MS) return hit.second
        }
        val fresh = runCatching {
            pluginManager.bookDetail(sourceId, bookUrl, loadEpisodes = false, loadFullPages = false)
        }.onFailure { Timber.tag("Plugin").w(it, "插件详情加载失败：%s", jsErrorMessage(it)) }.getOrNull()
        if (fresh != null) {
            synchronized(pluginDetailLock) {
                metaDetailCache.remove(pluginKey)
                metaDetailCache[pluginKey] = System.currentTimeMillis() to fresh
                while (metaDetailCache.size > 24) {
                    metaDetailCache.remove(metaDetailCache.keys.first())
                }
            }
        }
        return fresh
    }

    /** 分集详情缓存 + 并发 single-flight：并发或重复请求同一本书分集时只发起一次网络/JS 加载 */
    private suspend fun cachedPluginEpisodes(
        pluginKey: String,
        sourceId: String,
        bookUrl: String,
        loadFullPages: Boolean
    ): com.freelist.data.plugin.PluginBookDetail {
        val cacheKey = "$pluginKey|$loadFullPages"
        val deferred: Deferred<com.freelist.data.plugin.PluginBookDetail> = synchronized(pluginDetailLock) {
            val hit = episodeDetailCache[cacheKey]
            if (hit != null && System.currentTimeMillis() - hit.first < PLUGIN_DETAIL_TTL_MS) {
                return hit.second
            }
            episodeInFlight[cacheKey] ?: run {
                val created = CompletableDeferred<com.freelist.data.plugin.PluginBookDetail>()
                episodeInFlight[cacheKey] = created
                repoScope.launch {
                    var result: com.freelist.data.plugin.PluginBookDetail? = null
                    var lastError: Throwable? = null
                    for (attempt in 0 until 3) {
                        try {
                            val fetched = pluginManager.bookDetail(
                                sourceId = sourceId,
                                bookUrl = bookUrl,
                                loadEpisodes = true,
                                loadFullPages = loadFullPages
                            )
                            if (fetched.episodes.isNotEmpty() || attempt == 2) {
                                result = fetched
                                break
                            }
                        } catch (t: Throwable) {
                            lastError = t
                        }
                        delay(350L * (attempt + 1))
                    }
                    synchronized(pluginDetailLock) { episodeInFlight.remove(cacheKey) }
                    val fetchedResult = result
                    if (fetchedResult != null) {
                        synchronized(pluginDetailLock) {
                            episodeDetailCache[cacheKey] = System.currentTimeMillis() to fetchedResult
                            while (episodeDetailCache.size > 24) {
                                episodeDetailCache.remove(episodeDetailCache.keys.first())
                            }
                        }
                        created.complete(fetchedResult)
                    } else {
                        Timber.tag("Plugin").w(lastError, "插件章节加载失败：%s", lastError?.let { jsErrorMessage(it) })
                        created.completeExceptionally(lastError ?: IllegalStateException("节目单加载失败，请稍后重试"))
                    }
                }
                created
            }
        }
        return deferred.await()
    }

    init {
        // 清理历史版本误把网页当 RSS 导入留下的 0 集无效记录（后台 IO 线程执行，不阻塞启动）
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                rssDao.getFeeds().forEach { feed ->
                    if (rssDao.getItems(feed.id).isEmpty()) {
                        rssDao.deleteFeed(feed.id)
                        Timber.tag("RSS").w("已自动移除 0 集无效订阅：%s", feed.url)
                    }
                }
            }
        }
    }
    @Volatile
    private var hotPluginCache: Pair<Long, List<PluginBook>>? = null

    override fun observeFeeds(): Flow<List<RssFeed>> =
        combine(rssDao.observeFeeds(), rssDao.observeFeedCounts()) { feeds, countRows ->
            val counts = countRows.associate { it.feedId to it.count }
            feeds.map { it.toDomain(itemCount = counts[it.id] ?: 0) }
        }.distinctUntilChanged()

    override suspend fun addFeed(url: String): Result<RssFeed> = withContext(Dispatchers.IO) {
        val cleaned = shareLinkResolver.extractFirstUrl(url) ?: url.trim()
        val target = try {
            shareLinkResolver.resolveOrNull(cleaned)
        } catch (t: Throwable) {
            return@withContext Result.Failure(AppError.Remote("分享链接转换失败：${friendlyFetchError(t)}"))
        }
        val first = addFeedInternal(target?.url ?: cleaned, pluginName = null)
        if (first is Result.Success) return@withContext first

        // 普通网页/番茄等未直接转出 RSS 时：1) 按作品名检索公开 RSS；2) 网页 og:audio 单集
        val isFanqie = shareLinkResolver.isFanqieHostUrl(cleaned) || shareLinkResolver.isFanqieHostUrl(url)
        val titleCandidates = mutableListOf<String>()
        shareLinkResolver.extractTitleFromText(url)?.let { titleCandidates.add(it) }
        shareLinkResolver.extractTitleFromText(cleaned)?.let { titleCandidates.add(it) }
        if (cleaned.startsWith("http")) {
            shareLinkResolver.extractPageTitle(cleaned)?.let { titleCandidates.add(it) }
        }
        if (titleCandidates.isNotEmpty()) {
            val matchedFeed = runCatching { shareLinkResolver.findPublicRssByTitle(titleCandidates) }.getOrNull()
            if (!matchedFeed.isNullOrBlank()) {
                val matched = addFeedInternal(matchedFeed, pluginName = null)
                if (matched is Result.Success) return@withContext matched
            }
        }

        if (isFanqie) {
            return@withContext Result.Failure(AppError.Remote("番茄听书/番茄畅听的音频为平台加密流，不对外开放 RSS；也未检索到该作品在其他平台的同名公开播客源，暂无法订阅"))
        }
        first
    }

    private suspend fun addFeedInternal(url: String, pluginName: String?, preParsed: FeedParser.ParsedFeed? = null): Result<RssFeed> = withContext(Dispatchers.IO) {
        val normalized = normalizeUrl(url)
        if (normalized == null) return@withContext Result.Failure(AppError.Remote("请输入有效的 RSS / Atom 或分享链接"))
        try {
            val parsed = if (preParsed != null) {
                preParsed
            } else if (normalized.startsWith(ShareLinkResolver.XYZ_SCHEME) || normalized.startsWith(ShareLinkResolver.NCM_SCHEME) || normalized.startsWith(ShareLinkResolver.LIZHI_SCHEME)) {
                FeedParser.parse(shareLinkResolver.buildSyntheticRssXml(normalized))
                    ?: throw IllegalStateException("暂未从该播客来源获取到公开可订阅的单集")
            } else {
                fetchAndParse(normalized, allowDiscovery = true)
            }
            if (parsed.items.isEmpty()) return@withContext Result.Failure(AppError.Remote("未解析到任何单集，请确认是有效的播客 RSS 地址"))
            val existing = rssDao.getFeedByUrl(normalized)
            val id = existing?.id ?: UUID.nameUUIDFromBytes(normalized.toByteArray()).toString()
            val now = System.currentTimeMillis()
            val entity = RssFeedEntity(
                id = id,
                url = normalized,
                title = parsed.title,
                author = parsed.author ?: existing?.author,
                coverUrl = parsed.coverUrl ?: existing?.coverUrl,
                description = parsed.description ?: existing?.description,
                pluginName = pluginName ?: existing?.pluginName,
                addedAt = existing?.addedAt ?: now,
                updatedAt = now
            )
            rssDao.upsertFeed(entity)
            rssDao.deleteItemsByFeed(id)
            val items = parsed.items.take(MAX_ITEMS).mapIndexed { index, item ->
                RssItemEntity(
                    id = stableItemId(id, item.guid, item.audioUrl, item.link, item.title, index),
                    feedId = id,
                    title = item.title.ifBlank { "第 ${index + 1} 集" },
                    audioUrl = item.audioUrl,
                    link = item.link,
                    durationMs = item.durationMs,
                    publishedAt = item.publishedAt,
                    description = item.description
                )
            }
            if (items.isNotEmpty()) rssDao.upsertItems(items)
            Result.Success(entity.toDomain(itemCount = items.size))
        } catch (t: Throwable) {
            Result.Failure(AppError.Remote(friendlyFetchError(t)))
        }
    }

    override suspend fun importOpml(content: String): Result<Int> = withContext(Dispatchers.IO) {
        val urls = try {
            parseOpmlUrls(content)
        } catch (t: Throwable) {
            return@withContext Result.Failure(AppError.Remote("OPML 解析失败：${t.message ?: "文件格式不正确"}"))
        }
        if (urls.isEmpty()) {
            return@withContext Result.Failure(AppError.Remote("未在 OPML 中找到 RSS 订阅地址（xmlUrl）"))
        }
        var success = 0
        var lastError: String? = null
        for (url in urls) {
            when (val r = addFeedInternal(url, pluginName = "OPML")) {
                is Result.Success -> success++
                is Result.Failure -> lastError = r.error.displayMessage()
            }
        }
        if (success == 0) {
            Result.Failure(AppError.Remote("共 ${urls.size} 个订阅，全部导入失败：${lastError ?: "网络异常"}"))
        } else {
            Result.Success(success)
        }
    }

    override suspend fun removeFeed(id: String) {
        rssDao.deleteFeed(id)
    }

    override suspend fun refreshFeed(id: String): Result<RssFeed> = withContext(Dispatchers.IO) {
        val existing = rssDao.getFeedById(id)
            ?: return@withContext Result.Failure(AppError.Remote("订阅源不存在"))
        addFeedInternal(existing.url, pluginName = existing.pluginName)
    }

    override suspend fun feedDetail(feedId: String): ContentCollection? {
        val pluginKey = pluginBookKeyOf(feedId)
        if (pluginKey != null) {
            val parsed = decodePluginBookKey(pluginKey) ?: return null
            val (sourceId, bookUrl, keyTitle) = parsed
            val cached = pluginBookCache[pluginKey]
            return withContext(Dispatchers.IO) {
                val detail = cachedPluginMeta(pluginKey, sourceId, bookUrl)
                val info = pluginManager.allSourceInfos().firstOrNull { it.id == sourceId }
                val fallback = cached
                ContentCollection(
                    id = collectionId(feedId),
                    sourceType = SourceType.RSS,
                    title = detail?.title?.takeIf { it.isNotBlank() } ?: fallback?.title?.takeIf { it.isNotBlank() } ?: keyTitle?.takeIf { it.isNotBlank() } ?: "插件听书",
                    author = detail?.author ?: fallback?.author,
                    coverUrl = detail?.coverUrl ?: fallback?.coverUrl,
                    description = detail?.intro ?: fallback?.intro,
                    category = listOfNotNull(info?.pluginName, info?.name ?: fallback?.sourceName)
                        .distinct().joinToString(" · ").ifBlank { "插件源" },
                    updatedAt = null,
                    itemCount = 0,
                    platformRef = PlatformRef(PLATFORM_KEY, feedId),
                    isFinished = detail?.status?.let { it.contains("完结") || it.contains("完本") },
                    isPaid = detail?.status?.let { if (it.contains("付费") || it.contains("会员")) true else null }
                )
            }
        }
        val entity = rssDao.getFeedById(feedId) ?: return null
        return entity.toCollection(itemCount = rssDao.getItems(feedId).size)
    }

    override suspend fun feedItems(feedId: String): List<PlayableItem> {
        val pluginKey = pluginBookKeyOf(feedId)
        if (pluginKey != null) {
            val (sourceId, bookUrl, keyTitle) = decodePluginBookKey(pluginKey) ?: return emptyList()
            return withContext(Dispatchers.IO) {
                val info = pluginManager.allSourceInfos().firstOrNull { it.id == sourceId }
                val cached = pluginBookCache[pluginKey]
                val detail = cachedPluginEpisodes(
                    pluginKey = pluginKey,
                    sourceId = sourceId,
                    bookUrl = bookUrl,
                    loadFullPages = info?.multipleEpisodePages == true
                )
                val cid = collectionId(feedId)
                val collectionTitle = detail.title?.takeIf { it.isNotBlank() } ?: cached?.title ?: keyTitle?.takeIf { it.isNotBlank() } ?: info?.name ?: "插件内容"
                val author = detail.author ?: cached?.author
                val cover = detail.coverUrl ?: cached?.coverUrl
                detail.episodes.mapIndexed { index, ep ->
                    val hash = md5Hex("$sourceId|${ep.url}")
                    PlayableItem(
                        id = "plugin:$sourceId:$hash",
                        collectionId = cid,
                        sourceType = SourceType.RSS,
                        title = ep.title.ifBlank { "第 ${index + 1} 集" },
                        audioUrl = null,
                        platformItemId = ep.url,
                        publishedAt = null,
                        durationMs = null,
                        description = if (ep.isFree) null else "可能需要会员或购买",
                        positionMs = 0L,
                        listened = false,
                        downloaded = false,
                        favorited = false,
                        collectionTitle = collectionTitle,
                        author = author,
                        coverUrl = cover
                    )
                }
            }
        }
        val feed = rssDao.getFeedById(feedId) ?: return emptyList()
        return rssDao.getItems(feedId).map { it.toPlayable(feed) }
    }

    // ---------------------------------------------------------------- JS 插件包

    override fun observePlugins(): Flow<List<InstalledPlugin>> =
        pluginManager.plugins.onStart {
            withContext(Dispatchers.IO) { pluginManager.ensureLoaded() }
        }

    override suspend fun importPluginZip(bytes: ByteArray, fallbackName: String?): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                if (PluginManager.isZipBytes(bytes)) {
                    val installed = pluginManager.installZip(bytes, fallbackName)
                    hotPluginCache = null
                    pluginInstalledResult(installed)
                } else {
                    Result.Failure(AppError.Remote("插件格式不正确：请选择 ZIP 格式的随身听书插件包（含 manifest.json 和 JS 脚本）"))
                }
            } catch (t: Throwable) {
                Result.Failure(AppError.Remote("导入插件失败：${t.message ?: "插件格式不正确"}"))
            }
        }

    private fun pluginInstalledResult(installed: InstalledPlugin): Result<String> =
        Result.Success("已导入插件「${installed.name}」v${installed.version}，共 ${installed.sourceCount} 个听书源")

    override suspend fun importPluginUrl(url: String): Result<String> = withContext(Dispatchers.IO) {
        val normalized = normalizeUrl(url)
            ?: return@withContext Result.Failure(AppError.Remote("请输入有效的插件链接"))
        try {
            val request = Request.Builder()
                .url(normalized)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                )
                .get()
                .build()
            val downloadClient = client.newBuilder()
                .followRedirects(true)
                .followSslRedirects(true)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
            val bytes = downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("下载失败（HTTP ${response.code}）")
                response.body?.bytes() ?: throw IllegalStateException("下载内容为空")
            }
            if (bytes.size > 12 * 1024 * 1024) {
                return@withContext Result.Failure(AppError.Remote("导入插件失败：插件包超过 12MB"))
            }
            val fallbackName = normalized.substringBefore('?').substringAfterLast('/').ifBlank { null }
            if (PluginManager.isZipBytes(bytes)) {
                val installed = pluginManager.installZip(bytes, fallbackName)
                hotPluginCache = null
                pluginInstalledResult(installed)
            } else {
                Result.Failure(AppError.Remote("链接下载的不是 ZIP 插件包，请确认填写的是随身听书插件 ZIP 直链"))
            }
        } catch (t: Throwable) {
            Result.Failure(AppError.Remote("导入插件失败：${t.message ?: "网络异常或文件格式不正确"}"))
        }
    }

    override suspend fun removePlugin(pluginId: String) {
        withContext(Dispatchers.IO) { pluginManager.uninstall(pluginId) }
        hotPluginCache = null
        pluginBookCache.clear()
        synchronized(pluginDetailLock) {
            metaDetailCache.clear()
            episodeDetailCache.clear()
        }
    }

    override suspend fun hotPluginCollections(): List<ContentCollection> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = hotPluginCache
        val pluginBooks = if (cached != null && now - cached.first < HOT_CACHE_TTL_MS) {
            cached.second
        } else {
            val fresh = runCatching { pluginManager.browseHot(limitSources = 12, perSource = 6) }
                .onFailure { Timber.tag("Plugin").w(it, "插件分类浏览失败") }
                .getOrDefault(emptyList())
            hotPluginCache = now to fresh
            fresh
        }
        pluginBooks.map { it.toPluginCollection() }.distinctBy { it.id }
    }

    override suspend fun searchPlugins(keyword: String): List<ContentCollection> {
        if (keyword.isBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            pluginManager.searchAll(keyword).map { it.toPluginCollection() }.distinctBy { it.id }
        }
    }

    override fun observePluginSources(): Flow<List<PluginBookSource>> =
        pluginManager.sourceStates.onStart {
            withContext(Dispatchers.IO) { pluginManager.ensureLoaded() }
        }

    override suspend fun getPluginSources(): List<PluginBookSource> =
        withContext(Dispatchers.IO) { pluginManager.allSourceStates() }

    override suspend fun checkPluginSource(sourceId: String): PluginBookSource =
        pluginManager.checkSource(sourceId)

    override fun setPluginSourceEnabled(sourceId: String, enabled: Boolean) {
        pluginManager.setSourcesEnabled(listOf(sourceId), enabled)
        hotPluginCache = null
    }

    override fun setPluginSourcesEnabled(sourceIds: List<String>, enabled: Boolean) {
        pluginManager.setSourcesEnabled(sourceIds, enabled)
        hotPluginCache = null
    }

    override fun getPluginSlowThresholdMs(): Long = pluginManager.getSlowThresholdMs()

    override fun setPluginSlowThresholdMs(ms: Long) {
        pluginManager.setSlowThresholdMs(ms)
    }

    override fun removePluginSource(sourceId: String) {
        pluginManager.removeSource(sourceId)
        hotPluginCache = null
        pluginBookCache.entries.removeAll { (key, _) -> pluginSourceId(key) == sourceId }
    }

    override suspend fun hotRssCollections(): List<ContentCollection> = withContext(Dispatchers.IO) {
        rssDao.getFeeds().map { feed -> feed.toCollection(itemCount = rssDao.getItems(feed.id).size) }
    }

    override suspend fun searchRss(keyword: String): List<ContentCollection> = withContext(Dispatchers.IO) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return@withContext hotRssCollections()
        val itemHitIds = rssDao.getFeedIdsWithItemTitle(kw).toHashSet()
        val counts = rssDao.getFeedCounts().associate { it.feedId to it.count }
        rssDao.getFeeds()
            .filter { feed ->
                feed.title.contains(kw, true) ||
                    feed.author?.contains(kw, true) == true ||
                    feed.description?.contains(kw, true) == true ||
                    feed.id in itemHitIds
            }
            .map { feed -> feed.toCollection(itemCount = counts[feed.id] ?: 0) }
    }

    override suspend fun resolveAudio(item: PlayableItem): ResolvedAudio? {
        if (!item.id.startsWith("plugin:")) return null
        val key = item.collectionId.removePrefix(COLLECTION_PREFIX)
        val sourceId = pluginSourceId(pluginBookKeyOf(key)) ?: return null
        val episodeUrl = item.platformItemId?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { pluginManager.resolveAudio(sourceId, episodeUrl) }
            .onFailure { Timber.tag("Plugin").w(it, "插件音频解析失败：%s", jsErrorMessage(it)) }
            .getOrNull()
    }

    // ---------------------------------------------------------------------

    private fun fetchAndParse(url: String, allowDiscovery: Boolean = false): FeedParser.ParsedFeed {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", if (url.contains("lizhi.fm")) "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36" else "Mozilla/5.0 (Linux; Android 14) FreeListening RSS Reader")
            .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, */*")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            FeedParser.parse(body)?.let { return it }
            if (allowDiscovery) {
                val rssHref = discoverRssFeedLink(body, url)
                if (!rssHref.isNullOrBlank() && rssHref != url) {
                    return runCatching { fetchAndParse(rssHref, allowDiscovery = false) }.getOrElse {
                        throw IllegalStateException("网页中的 RSS 源不可用：${it.message}")
                    }
                }
            }
            val ogXml = runCatching { shareLinkResolver.buildOgAudioRss(url, body) }.getOrNull()
            if (ogXml != null) {
                val ogParsed = runCatching { FeedParser.parse(ogXml) }.getOrNull()
                if (ogParsed != null && ogParsed.items.isNotEmpty()) return ogParsed
            }
            throw IllegalStateException("未解析到播客单集，请确认粘贴的是完整的播客分享链接或 RSS 地址")
        }
    }

    private fun parseOpmlUrls(content: String): List<String> {
        val text = content.trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return emptyList()
        val parser = android.util.Xml.newPullParser()
        parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(java.io.StringReader(text))
        val urls = LinkedHashSet<String>()
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG && (parser.name ?: "").equals("outline", true)) {
                val url = parser.getAttributeValue(null, "xmlUrl")
                    ?: parser.getAttributeValue(null, "xmlurl")
                    ?: parser.getAttributeValue(null, "XMLURL")
                if (!url.isNullOrBlank()) urls += url.trim()
            }
            event = parser.next()
        }
        return urls.toList()
    }

    private fun discoverRssFeedLink(html: String, pageUrl: String): String? {
        val base = pageUrl.toHttpUrlOrNull() ?: return null
        val linkTags = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).map { it.value }
        for (tag in linkTags) {
            val type = Regex("type\\s*=\\s*['\"]([^'\"]+)['\"]", RegexOption.IGNORE_CASE)
                .find(tag)?.groupValues?.get(1).orEmpty()
            if (type.contains("rss", true) || type.contains("atom", true) || type.contains("xml", true)) {
                val href = Regex("href\\s*=\\s*['\"]([^'\"]+)['\"]", RegexOption.IGNORE_CASE)
                    .find(tag)?.groupValues?.get(1)?.trim()
                if (!href.isNullOrBlank()) {
                    val resolved = base.resolve(href)?.toString()
                    if (resolved != null) return resolved
                }
            }
        }
        return null
    }

    private fun normalizeUrl(raw: String): String? {
        var url = raw.trim()
        if (url.startsWith(ShareLinkResolver.XYZ_SCHEME) || url.startsWith(ShareLinkResolver.NCM_SCHEME) || url.startsWith(ShareLinkResolver.LIZHI_SCHEME)) return url
        if (url.isEmpty()) return null
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            url = "https://$url"
        }
        val parsed = url.toHttpUrlOrNull() ?: return null
        val authority = parsed.host
        // 防止非 URL 中文文本被 IDN 转成乱码域名后发起 DNS 查询
        if (parsed.host.startsWith("xn--") && !url.lowercase().contains("xn--")) {
            val rawAuthority = url.substringAfter("://").substringBefore("/").substringBefore(":")
            if (!rawAuthority.all { it.code < 128 }) return null
        }
        if (authority.isBlank() || !authority.contains('.')) return null
        return url
    }

    private fun friendlyFetchError(t: Throwable): String {
        return when (t) {
            is java.net.UnknownHostException -> "无法找到该订阅网址（域名解析失败），请检查链接是否完整或网络是否正常"
            is java.net.SocketTimeoutException -> "连接订阅源超时，请检查网络后重试"
            is javax.net.ssl.SSLException -> "订阅源 HTTPS 证书校验失败"
            else -> t.message?.takeIf { it.isNotBlank() } ?: "网络异常，请稍后重试"
        }
    }

    private fun stableItemId(feedId: String, guid: String?, audioUrl: String?, link: String?, title: String, index: Int): String {
        val key = guid?.takeIf { it.isNotBlank() }
            ?: audioUrl?.takeIf { it.isNotBlank() }
            ?: link?.takeIf { it.isNotBlank() }
            ?: "$title#$index"
        val hash = UUID.nameUUIDFromBytes("$feedId|$key".toByteArray()).toString()
        return "rss:$hash"
    }

    private fun RssFeedEntity.toDomain(itemCount: Int): RssFeed = RssFeed(
        id = id,
        url = url,
        title = title,
        author = author,
        coverUrl = coverUrl,
        description = description,
        itemCount = itemCount,
        updatedAt = updatedAt,
        pluginName = pluginName
    )

    private fun RssFeedEntity.toCollection(itemCount: Int): ContentCollection = ContentCollection(
        id = collectionId(this.id),
        sourceType = SourceType.RSS,
        title = title,
        author = author,
        coverUrl = coverUrl,
        description = description,
        category = pluginName ?: "RSS",
        updatedAt = updatedAt,
        itemCount = itemCount,
        platformRef = PlatformRef(PLATFORM_KEY, id)
    )

    private fun RssItemEntity.toPlayable(feed: RssFeedEntity): PlayableItem = PlayableItem(
        id = id,
        collectionId = collectionId(feed.id),
        sourceType = SourceType.RSS,
        title = title,
        audioUrl = audioUrl,
        platformItemId = id,
        publishedAt = publishedAt,
        durationMs = durationMs,
        description = description,
        positionMs = 0L,
        listened = false,
        downloaded = false,
        favorited = false,
        collectionTitle = feed.title,
        author = feed.author,
        coverUrl = feed.coverUrl
    )

    private fun PluginBook.toPluginCollection(): ContentCollection {
        val key = encodePluginBookKey(sourceId, bookUrl, title)
        pluginBookCache[key] = this
        if (pluginBookCache.size > 1200) {
            pluginBookCache.keys.take(300).forEach { pluginBookCache.remove(it) }
        }
        return ContentCollection(
            id = collectionId(key),
            sourceType = SourceType.RSS,
            title = title,
            author = author,
            coverUrl = coverUrl,
            description = intro,
            category = sourceName,
            updatedAt = null,
            itemCount = 0,
            platformRef = PlatformRef(PLATFORM_KEY, key)
        )
    }

    private fun encodePluginBookKey(sourceId: String, bookUrl: String, title: String = ""): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val encodedUrl = enc.encodeToString(bookUrl.toByteArray(Charsets.UTF_8))
        val suffix = if (title.isBlank()) "" else ":" + enc.encodeToString(title.toByteArray(Charsets.UTF_8))
        return "$PLUGIN_BOOK_PREFIX$sourceId:$encodedUrl$suffix"
    }

    private fun decodePluginBookKey(pluginKey: String): Triple<String, String, String?>? {
        val rest = pluginKey.removePrefix(PLUGIN_BOOK_PREFIX)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        val sourceId = rest.substring(0, sep)
        val tail = rest.substring(sep + 1)
        val titleSep = tail.indexOf(':')
        val encoded = if (titleSep >= 0) tail.substring(0, titleSep) else tail
        val encodedTitle = if (titleSep >= 0 && titleSep < tail.lastIndex) tail.substring(titleSep + 1) else null
        val decoder = Base64.getUrlDecoder()
        val bookUrl = runCatching { String(decoder.decode(encoded), Charsets.UTF_8) }.getOrNull() ?: return null
        val title = encodedTitle?.let { runCatching { String(decoder.decode(it), Charsets.UTF_8) }.getOrNull() }
        return Triple(sourceId, bookUrl, title)
    }

    /** 把发现页传入的 feedId（rss: 前缀已剥离）转换成插件书籍 key；普通 RSS 返回 null */
    private fun pluginBookKeyOf(feedId: String): String? =
        feedId.takeIf { it.startsWith(PLUGIN_BOOK_PREFIX) }

    private fun pluginSourceId(pluginKey: String?): String? {
        if (pluginKey == null) return null
        val rest = pluginKey.removePrefix(PLUGIN_BOOK_PREFIX)
        val sep = rest.indexOf(':')
        return if (sep > 0) rest.substring(0, sep) else null
    }

    private fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val PLATFORM_KEY = "rss"
        private const val COLLECTION_PREFIX = "rss:"
        private const val PLUGIN_BOOK_PREFIX = "pluginbook:"
        private const val HOT_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val PLUGIN_DETAIL_TTL_MS = 90 * 1000L
        private const val MAX_ITEMS = 300
        fun collectionId(feedId: String): String = "rss:$feedId"
    }
}