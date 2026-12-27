package com.freelist.data.other

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 把播客分享链接解析为可直接订阅的 RSS 地址：
 * - 小宇宙播客/单集分享链接与 xyzfm.link 短链：优先反查官方完整 RSS，找不到时用网页公开的最新单集生成 RSS
 * - Apple 播客分享链接：通过 iTunes Lookup 查询官方 feedUrl
 * 小宇宙本地生成的 RSS 使用 xyzrss://<pid> 伪协议持久化，刷新时重新拉取网页数据。
 */
internal class ShareLinkResolver(private val client: OkHttpClient) {

    data class ResolvedTarget(val url: String, val isSynthetic: Boolean)

    companion object {
        const val XYZ_SCHEME = "xyzrss://"
        private const val XYZ_SITE = "https://www.xiaoyuzhoufm.com"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val NEXT_DATA_RE = Regex(
            "(?s)<script id=\"__NEXT_DATA__\"[^>]*>(.*?)</script>"
        )
        private val URL_IN_TEXT_RE = Regex("https?://[^\\s<>\"'，。！？、；：）\\]】」』]+", RegexOption.IGNORE_CASE)
        private val XYZ_PODCAST_RE = Regex("xiaoyuzhoufm\\.com/podcast/([A-Za-z0-9]{20,24})", RegexOption.IGNORE_CASE)
        private val XYZ_EPISODE_RE = Regex("xiaoyuzhoufm\\.com/episode/([A-Za-z0-9]{20,24})", RegexOption.IGNORE_CASE)
        private val APPLE_ID_RE = Regex("(?:[?&]i=|/id)(\\d{5,})", RegexOption.IGNORE_CASE)
        private val XML_FORBIDDEN_RE = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]")
    }

    fun extractFirstUrl(raw: String): String? {
        val trimmed = raw.trim().trim('<', '>', '"', '\'')
        if (trimmed.isEmpty()) return null
        val match = URL_IN_TEXT_RE.find(trimmed)?.value
            ?: return trimmed.takeIf { !it.contains(" ") && !it.contains("　") }
        return match.trimEnd('.', ',', ';', ':', '!', '?', '。', '，')
    }

    /** 识别已知分享链接并转换为 RSS 目标；非分享链接返回 null 走普通 RSS 抓取 */
    suspend fun resolveOrNull(rawInput: String): ResolvedTarget? = withContext(Dispatchers.IO) {
        val url = extractFirstUrl(rawInput) ?: return@withContext null
        when {
            url.startsWith(XYZ_SCHEME) -> ResolvedTarget(url, isSynthetic = true)
            url.contains("xiaoyuzhoufm.com", ignoreCase = true) || url.contains("xyzfm.link", ignoreCase = true) -> {
                val pid = resolveXiaoyuzhouPid(url)
                val pod = loadXiaoyuzhouPodcast(pid)
                val officialFeed = findOfficialXiaoyuzhouFeed(pod)
                val usableOfficial = officialFeed?.takeIf { url ->
                    runCatching { FeedParser.parse(httpGet(url, maxRetries = 1).first)?.items?.isNotEmpty() == true }
                        .getOrDefault(false)
                }
                if (usableOfficial != null) {
                    ResolvedTarget(usableOfficial, isSynthetic = false)
                } else {
                    ResolvedTarget(XYZ_SCHEME + pid, isSynthetic = true)
                }
            }
            (url.contains("podcasts.apple.com", ignoreCase = true) || url.contains("itunes.apple.com", ignoreCase = true)) -> {
                val feedUrl = resolveApplePodcastFeed(url)
                ResolvedTarget(feedUrl, isSynthetic = false)
            }
            else -> null
        }
    }

    /** 根据 xyzrss://<pid> 伪链接实时重新生成最新公开单集的 RSS XML */
    suspend fun buildSyntheticRssXml(feedUrl: String): String = withContext(Dispatchers.IO) {
        val pid = feedUrl.removePrefix(XYZ_SCHEME).trim()
        require(pid.matches(Regex("[A-Za-z0-9]{20,24}"))) { "无效的小宇宙播客标识" }
        renderXiaoyuzhouRss(loadXiaoyuzhouPodcast(pid))
    }

    // ---------------------------------------------------------------- 小宇宙

    private fun resolveXiaoyuzhouPid(initialUrl: String): String {
        var url = initialUrl
        if (url.contains("xyzfm.link", ignoreCase = true)) {
            val (_, finalUrl, body) = httpGet(url)
            val combined = "$finalUrl\n$body"
            XYZ_PODCAST_RE.find(combined)?.groupValues?.get(1)?.let { return it }
            val episodeId = XYZ_EPISODE_RE.find(combined)?.groupValues?.get(1)
            if (episodeId != null) return pidOfEpisode(episodeId)
            url = finalUrl
        }
        XYZ_PODCAST_RE.find(url)?.groupValues?.get(1)?.let { return it }
        XYZ_EPISODE_RE.find(url)?.groupValues?.get(1)?.let { return pidOfEpisode(it) }
        throw IllegalStateException("无法识别小宇宙链接中的播客或单集 ID")
    }

    private fun pidOfEpisode(episodeId: String): String {
        val (html) = httpGet("$XYZ_SITE/episode/$episodeId")
        val pageProps = extractNextData(html)
            ?.optJSONObject("props")?.optJSONObject("pageProps")
            ?: throw IllegalStateException("读取小宇宙单集页面失败，请稍后重试")
        val episode = pageProps.optJSONObject("episode")
        val pid = episode?.optString("pid")?.takeIf { it.isNotBlank() }
            ?: pageProps.optJSONObject("podcast")?.optString("pid")
        return pid?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("单集未关联到播客")
    }

    private fun loadXiaoyuzhouPodcast(pid: String): JSONObject {
        val (html) = httpGet("$XYZ_SITE/podcast/$pid")
        val pod = extractNextData(html)
            ?.optJSONObject("props")?.optJSONObject("pageProps")
            ?.optJSONObject("podcast")
            ?: throw IllegalStateException("小宇宙播客不存在或页面暂时受限")
        return pod
    }

    private fun extractNextData(html: String): JSONObject? {
        val raw = NEXT_DATA_RE.find(html)?.groupValues?.get(1) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    /** 反查官方完整 RSS：优先 feed.xyzfm.space，其他域名需 XML 内包含播客 pid 以防同名串台 */
    private fun findOfficialXiaoyuzhouFeed(pod: JSONObject): String? {
        val title = pod.optString("title").trim()
        if (title.isEmpty()) return null
        val terms = linkedSetOf(title)
        val podcasters = pod.optJSONArray("podcasters")
        if (podcasters != null) {
            for (i in 0 until minOf(2, podcasters.length())) {
                val nick = podcasters.optJSONObject(i)?.optString("nickname")?.trim()
                if (!nick.isNullOrBlank()) terms.add(nick)
            }
        }

        val candidateFeeds = linkedSetOf<String>()
        for (country in listOf("cn", "us")) {
            for (term in terms.take(2)) {
                val searchUrl = "https://itunes.apple.com/search?term=" +
                    URLEncoder.encode(term, "UTF-8") +
                    "&entity=podcast&country=$country&limit=15"
                val body = runCatching { httpGet(searchUrl, maxRetries = 1).first }.getOrNull() ?: continue
                val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: continue
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val name = item.optString("collectionName").trim()
                    val feed = item.optString("feedUrl").trim()
                    if (name.equals(title, ignoreCase = true) && feed.startsWith("http")) {
                        candidateFeeds.add(feed)
                    }
                }
            }
            if (candidateFeeds.isNotEmpty()) break
        }

        candidateFeeds.firstOrNull { it.contains("feed.xyzfm.space") }?.let { return it }

        for (feed in candidateFeeds.take(3)) {
            val body = runCatching { httpGet(feed, maxRetries = 1).first }.getOrNull() ?: continue
            if (pidOfPod(pod).isNotBlank() && body.contains(pidOfPod(pod))) return feed
        }
        return null
    }

    private fun pidOfPod(pod: JSONObject): String = pod.optString("pid").trim()

    private fun renderXiaoyuzhouRss(pod: JSONObject): String {
        val pid = pidOfPod(pod)
        val title = pod.optString("title").ifBlank { "小宇宙播客" }
        val image = pod.optJSONObject("image")?.optString("picUrl").orEmpty()
        val link = "$XYZ_SITE/podcast/$pid"
        val desc = pod.optString("description").ifBlank { pod.optString("brief") }
        val author = pod.optJSONArray("podcasters")?.let { arr ->
            (0 until arr.length()).firstNotNullOfOrNull { i ->
                arr.optJSONObject(i)?.optString("nickname")?.takeIf { it.isNotBlank() }
            }
        }.orEmpty()

        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<rss version=\"2.0\" xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\" xmlns:content=\"http://purl.org/rss/1.0/modules/content/\">\n")
        sb.append("<channel>\n")
        sb.append("<title>").append(xmlEscape(title)).append("</title>\n")
        sb.append("<link>").append(xmlEscape(link)).append("</link>\n")
        sb.append("<description>").append(cdata(desc)).append("</description>\n")
        sb.append("<language>zh-cn</language>\n")
        if (image.isNotBlank()) {
            sb.append("<itunes:image href=\"").append(xmlEscape(image)).append("\"/>\n")
            sb.append("<image><url>").append(xmlEscape(image)).append("</url><title>").append(xmlEscape(title)).append("</title><link>").append(xmlEscape(link)).append("</link></image>\n")
        }
        sb.append("<itunes:author>").append(xmlEscape(author.ifBlank { title })).append("</itunes:author>\n")
        sb.append("<itunes:keywords>$pid</itunes:keywords>\n")

        val episodes = pod.optJSONArray("episodes")
        var count = 0
        if (episodes != null) {
            for (i in 0 until episodes.length()) {
                if (count >= 15) break
                val ep = episodes.optJSONObject(i) ?: continue
                val payType = ep.optString("payType").ifBlank { "FREE" }
                if (payType != "FREE" || ep.optBoolean("isPrivateMedia", false)) continue
                val eid = ep.optString("eid").ifBlank { "ep_${pid}_$i" }
                val mediaKey = ep.optString("mediaKey")
                val audioUrl = ep.optJSONObject("enclosure")?.optString("url")
                    ?.takeIf { it.isNotBlank() }
                    ?: ep.optJSONObject("media")?.optJSONObject("source")?.optString("url")
                        ?.takeIf { it.isNotBlank() }
                    ?: mediaKey.takeIf { it.isNotBlank() }?.let { "https://media.xyzcdn.net/$it" }
                    ?: continue
                val epTitle = ep.optString("title").ifBlank { "第 ${count + 1} 集" }
                val pubDate = ep.optString("pubDate")
                val durationSec = ep.optDouble("duration", 0.0).toLong().coerceAtLeast(0L)
                val mediaSize = ep.optJSONObject("media")?.optLong("size", 0L) ?: 0L
                val mime = ep.optJSONObject("media")?.optString("mimeType")?.takeIf { it.isNotBlank() } ?: "audio/mpeg"
                val shownotes = ep.optString("shownotes").ifBlank { ep.optString("description") }

                sb.append("<item>")
                sb.append("<title>").append(xmlEscape(epTitle)).append("</title>")
                sb.append("<link>").append(xmlEscape("$XYZ_SITE/episode/$eid")).append("</link>")
                sb.append("<guid isPermaLink=\"false\">").append(xmlEscape(eid)).append("</guid>")
                if (pubDate.isNotBlank()) sb.append("<pubDate>").append(xmlEscape(pubDate)).append("</pubDate>")
                sb.append("<description>").append(cdata(shownotes)).append("</description>")
                sb.append("<enclosure url=\"").append(xmlEscape(audioUrl)).append("\" length=\"").append(mediaSize.coerceAtLeast(0L)).append("\" type=\"").append(xmlEscape(mime)).append("\"/>")
                if (durationSec > 0L) sb.append("<itunes:duration>").append(durationSec).append("</itunes:duration>")
                sb.append("</item>\n")
                count++
            }
        }
        sb.append("</channel>\n</rss>")
        return sb.toString()
    }

    // ---------------------------------------------------------------- Apple 播客

    private fun resolveApplePodcastFeed(url: String): String {
        // Apple 单集分享链接通常带节目 id=... 或路径 /id...，优先取节目 ID（路径中的 id）
        val collectionId = Regex("/id(\\d{5,})").find(url)?.groupValues?.get(1)
            ?: APPLE_ID_RE.find(url)?.groupValues?.get(1)
            ?: throw IllegalStateException("未识别到 Apple 播客节目 ID，请复制完整分享链接")
        val lookupUrl = "https://itunes.apple.com/lookup?id=$collectionId&country=cn"
        var body = httpGet(lookupUrl, maxRetries = 1).first
        var results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull()
        if (results == null || results.length() == 0) {
            body = httpGet("https://itunes.apple.com/lookup?id=$collectionId&country=us", maxRetries = 1).first
            results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull()
        }
        val feedUrl = results?.let { arr ->
            (0 until arr.length()).firstNotNullOfOrNull { i ->
                arr.optJSONObject(i)?.optString("feedUrl")?.takeIf { it.startsWith("http") }
            }
        } ?: throw IllegalStateException("Apple 播客未返回该节目的 RSS 源（可能仅限中国区外或已下架）")
        return feedUrl
    }

    // ---------------------------------------------------------------- HTTP / XML 工具

    private fun httpGet(url: String, maxRetries: Int = 2): Triple<String, String, okhttp3.Headers> {
        var lastError: Exception? = null
        repeat(maxRetries + 1) { attempt ->
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", DESKTOP_UA)
                    .header("Accept", "text/html,application/xml,application/json,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .get()
                    .build()
                client.newBuilder()
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                    .newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                        val body = response.body?.string().orEmpty()
                        return Triple(body, response.request.url.toString(), response.headers)
                    }
            } catch (e: Exception) {
                lastError = e
                if (e.message?.contains("HTTP 404") == true || e.message?.contains("HTTP 403") == true) throw e
                if (attempt < maxRetries) Thread.sleep(400L)
            }
        }
        throw lastError ?: IllegalStateException("网络请求失败")
    }

    private fun xmlEscape(raw: String): String =
        raw.cleanXmlChars()
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    private fun cdata(raw: String): String =
        "<![CDATA[" + raw.cleanXmlChars().replace("]]>", "]]]]><![CDATA[>") + "]]>"

    private fun String.cleanXmlChars(): String = XML_FORBIDDEN_RE.replace(this, "")
}
