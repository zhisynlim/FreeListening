package com.freelist.data.other

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant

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
        const val NCM_SCHEME = "ncmrss://"
        const val LIZHI_SCHEME = "lizhirss://"
        private const val XYZ_SITE = "https://www.xiaoyuzhoufm.com"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val NEXT_DATA_RE = Regex(
            "(?s)<script id=\"__NEXT_DATA__\"[^>]*>(.*?)</script>"
        )
        private val URL_IN_TEXT_RE = Regex("""https?://[^\s<>"'，。！？、；：（）()\[\]【】「」『』]+""", RegexOption.IGNORE_CASE)
        private val BARE_SHARE_URL_RE = Regex("""(?:(?:[a-z0-9-]+\.)*163cn\.tv|(?:[a-z0-9-]+\.)*novelfm\.com|(?:[a-z0-9-]+\.)*changdunovel\.com|xyzfm\.link|(?:[a-z0-9-]+\.)*xiaoyuzhoufm\.com|(?:[a-z0-9-]+\.)*lizhi\.fm|(?:[a-z0-9-]+\.)*ximalaya\.com|xima\.tv|music\.163\.com|y\.music\.163\.com)/[^\s<>"'，。！？、；：（）()\[\]【】「」『』]+""", RegexOption.IGNORE_CASE)
        private val XYZ_PODCAST_RE = Regex("xiaoyuzhoufm\\.com/podcast/([A-Za-z0-9]{20,24})", RegexOption.IGNORE_CASE)
        private val XYZ_EPISODE_RE = Regex("xiaoyuzhoufm\\.com/episode/([A-Za-z0-9]{20,24})", RegexOption.IGNORE_CASE)
        private val APPLE_ID_RE = Regex("(?:[?&]i=|/id)(\\d{5,})", RegexOption.IGNORE_CASE)
        private val XML_FORBIDDEN_RE = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]")
    }

    fun extractFirstUrl(raw: String): String? {
        val trimmed = raw.trim().trim('<', '>', '"', '\'')
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith(XYZ_SCHEME) || trimmed.startsWith(NCM_SCHEME) || trimmed.startsWith(LIZHI_SCHEME)) return trimmed
        val httpUrl = URL_IN_TEXT_RE.find(trimmed)?.value?.trimEnd('.', ',', ';', ':', '!', '?', '。', '，')
        if (!httpUrl.isNullOrBlank()) return httpUrl
        val bare = BARE_SHARE_URL_RE.find(trimmed)?.value?.trimEnd('.', ',', ';', ':', '!', '?', '。', '，')
        if (!bare.isNullOrBlank()) return "https://$bare"
        // 没有提取到明确链接时，仅当整段本身就是无空白、纯 ASCII 的域名/地址才当作地址，避免把中文口令拼成非法域名
        return trimmed.takeIf { !it.any(Char::isWhitespace) && it.all { ch -> ch.code < 128 } }
    }

    /** 识别已知分享链接并转换为 RSS 目标；非分享链接返回 null 走普通 RSS 抓取 */
    suspend fun resolveOrNull(rawInput: String): ResolvedTarget? = withContext(Dispatchers.IO) {
        val url = extractFirstUrl(rawInput) ?: return@withContext null
        when {
            url.startsWith(XYZ_SCHEME) || url.startsWith(NCM_SCHEME) || url.startsWith(LIZHI_SCHEME) -> ResolvedTarget(url, isSynthetic = true)
            url.contains("lizhi.fm", ignoreCase = true) -> resolveLizhiTarget(url)
            url.contains("ximalaya.com", ignoreCase = true) || url.contains("xima.tv", ignoreCase = true) -> {
                ResolvedTarget(resolveXimalayaRssUrl(url), isSynthetic = false)
            }
            url.contains("163cn.tv", ignoreCase = true) || url.contains("music.163.com", ignoreCase = true) -> {
                ResolvedTarget(resolveNetEaseRssUrl(url), isSynthetic = true)
            }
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
        if (feedUrl.startsWith(NCM_SCHEME)) {
            return@withContext renderNetEaseRss(feedUrl)
        }
        if (feedUrl.startsWith(LIZHI_SCHEME)) {
            return@withContext renderLizhiRss(feedUrl.removePrefix(LIZHI_SCHEME).trim())
        }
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

    // ---------------------------------------------------------------- 网易云音乐播客/电台

    private fun resolveNetEaseRssUrl(initialUrl: String): String {
        var url = initialUrl
        val (_, finalUrl, body) = httpGet(url, maxRetries = 1)
        val combined = "$url\n$finalUrl\n$body"

        fun extractTypedId(type: String): String? {
            val re = Regex("""/$type\b[^#]*?[?&]id=(\d+)""", RegexOption.IGNORE_CASE)
            re.find(combined)?.groupValues?.get(1)?.let { return it }
            // 兼容 hash 路由如 music.163.com/#/program?id=123
            val hashRe = Regex("""#/$type\?id=(\d+)""", RegexOption.IGNORE_CASE)
            hashRe.find(combined)?.groupValues?.get(1)?.let { return it }
            // 有些分享跳转链接参数直接为 programId / djRadioId / songId
            val key = if (type == "djradio") "djRadioId" else "${type}Id"
            Regex("""[?&]$key=(\d+)""", RegexOption.IGNORE_CASE).find(combined)?.groupValues?.get(1)?.let { return it }
            return null
        }

        extractTypedId("program")?.let { programId ->
            val detail = JSONObject(httpGet(
                "https://music.163.com/api/dj/program/detail?id=$programId", maxRetries = 1
            ).first)
            val program = detail.optJSONObject("program")
                ?: throw IllegalStateException("未找到该网易云节目，可能已下架")
            val radioId = program.optJSONObject("radio")?.optString("id")
            if (!radioId.isNullOrBlank() && radioId != "0") {
                return NCM_SCHEME + radioId
            }
            // 电台信息缺失时退化为单曲订阅，保证声音仍可听
            val songId = program.optJSONObject("mainSong")?.optString("id")
            if (!songId.isNullOrBlank()) return "${NCM_SCHEME}song/$songId"
            throw IllegalStateException("该节目未关联到网易云电台")
        }

        extractTypedId("djradio")?.let { return NCM_SCHEME + it }

        extractTypedId("song")?.let { return "${NCM_SCHEME}song/$it" }

        throw IllegalStateException("未识别到网易云播客/电台链接，请复制节目或电台的分享链接")
    }

    private fun renderNetEaseRss(ncmUrl: String): String {
        if (ncmUrl.startsWith("${NCM_SCHEME}song/")) {
            val songId = ncmUrl.removePrefix("${NCM_SCHEME}song/").trim()
            val body = ncmGet("https://music.163.com/api/song/detail/?id=$songId&ids=%5B$songId%5D")
            val song = JSONObject(body).optJSONArray("songs")?.optJSONObject(0)
                ?: throw IllegalStateException("未获取到该网易云声音信息")
            val name = song.optString("name").ifBlank { "网易云音乐声音" }
            val artist = song.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
            val cover = song.optJSONObject("album")?.optString("picUrl").orEmpty()
            val durSec = (song.optLong("duration", 0L) / 1000L).coerceAtLeast(0L)
            val audio = "https://music.163.com/song/media/outer/url?id=$songId.mp3"
            val link = "https://music.163.com/song?id=$songId"
            return buildString {
                append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                append("<rss version=\"2.0\" xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\">\n<channel>\n")
                append("<title>").append(xmlEscape(name)).append("</title>\n")
                append("<link>").append(xmlEscape(link)).append("</link>\n")
                append("<description>").append(cdata("网易云音乐声音：$name")).append("</description>\n")
                if (cover.isNotBlank()) append("<itunes:image href=\"").append(xmlEscape(cover)).append("\"/>\n")
                append("<itunes:author>").append(xmlEscape(artist.ifBlank { "网易云音乐" })).append("</itunes:author>\n")
                append("<item><title>").append(xmlEscape(name)).append("</title>")
                append("<link>").append(xmlEscape(link)).append("</link>")
                append("<guid isPermaLink=\"false\">ncm_song_").append(songId).append("</guid>")
                append("<enclosure url=\"").append(xmlEscape(audio)).append("\" length=\"0\" type=\"audio/mpeg\"/>")
                if (durSec > 0) append("<itunes:duration>").append(durSec).append("</itunes:duration>")
                append("</item>\n</channel>\n</rss>")
            }
        }

        val radioId = ncmUrl.removePrefix(NCM_SCHEME).trim()
        require(radioId.all { it.isDigit() }) { "无效的网易云电台标识" }
        val radioBody = ncmGet("https://music.163.com/api/djradio/get?id=$radioId")
        val radio = JSONObject(radioBody).optJSONObject("djRadio")
            ?: throw IllegalStateException("未获取到网易云电台信息")
        val title = radio.optString("name").ifBlank { "网易云播客" }
        val cover = radio.optString("picUrl").ifBlank { radio.optString("picImg") }
        val desc = radio.optString("desc").ifBlank { radio.optString("briefDesc") }.ifBlank { title }
        val djName = radio.optJSONObject("dj")?.optString("nickname").orEmpty()
        val link = "https://music.163.com/djradio?id=$radioId"

        // 单页拉取最新 50 集（避免高频分页触发网易云 406 限频）
        val programsBody = ncmGet(
            "https://music.163.com/api/dj/program/byradio",
            FormBody.Builder().add("radioId", radioId).add("limit", "50").add("offset", "0").build()
        )
        val programs = JSONObject(programsBody).optJSONArray("programs")
            ?: throw IllegalStateException("未获取到该电台的节目列表")

        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<rss version=\"2.0\" xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\">\n<channel>\n")
        sb.append("<title>").append(xmlEscape(title)).append("</title>\n")
        sb.append("<link>").append(xmlEscape(link)).append("</link>\n")
        sb.append("<description>").append(cdata(desc)).append("</description>\n")
        sb.append("<language>zh-cn</language>\n")
        if (cover.isNotBlank()) {
            sb.append("<itunes:image href=\"").append(xmlEscape(cover)).append("\"/>\n")
        }
        sb.append("<itunes:author>").append(xmlEscape(djName.ifBlank { title })).append("</itunes:author>\n")

        var count = 0
        for (i in 0 until programs.length()) {
            val p = programs.optJSONObject(i) ?: continue
            val songId = p.optJSONObject("mainSong")?.optString("id")?.takeIf { it.isNotBlank() && it != "0" }
                ?: p.optString("mainTrackId").takeIf { it.isNotBlank() && it != "0" }
                ?: continue
            val pid = p.optString("id").ifBlank { songId }
            val epTitle = p.optString("name").ifBlank { "第 ${count + 1} 集" }
            val createTime = p.optLong("createTime", 0L)
            val pubDate = if (createTime > 0) Instant.ofEpochMilli(createTime).toString() else ""
            val durSec = (p.optLong("duration", 0L) / 1000L).coerceAtLeast(0L)
            val epDesc = p.optString("description").ifBlank { p.optString("programDesc") }.ifBlank { epTitle }
            val epCover = p.optString("coverUrl").ifBlank { cover }
            val audio = "https://music.163.com/song/media/outer/url?id=$songId.mp3"

            sb.append("<item>")
            sb.append("<title>").append(xmlEscape(epTitle)).append("</title>")
            sb.append("<link>").append(xmlEscape("https://music.163.com/program?id=$pid")).append("</link>")
            sb.append("<guid isPermaLink=\"false\">ncm_").append(pid).append("</guid>")
            if (pubDate.isNotBlank()) sb.append("<pubDate>").append(pubDate).append("</pubDate>")
            sb.append("<description>").append(cdata(epDesc)).append("</description>")
            sb.append("<enclosure url=\"").append(xmlEscape(audio)).append("\" length=\"0\" type=\"audio/mpeg\"/>")
            if (durSec > 0) sb.append("<itunes:duration>").append(durSec).append("</itunes:duration>")
            if (epCover.isNotBlank()) sb.append("<itunes:image href=\"").append(xmlEscape(epCover)).append("\"/>")
            sb.append("</item>\n")
            count++
        }
        if (count == 0) throw IllegalStateException("该网易云电台暂无可订阅的公开声音")
        sb.append("</channel>\n</rss>")
        return sb.toString()
    }

    private fun ncmGet(url: String, form: FormBody? = null): String {
        var lastErr: Exception? = null
        repeat(3) { attempt ->
            try {
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", DESKTOP_UA)
                    .header("Referer", "https://music.163.com/")
                    .header("Accept", "application/json,text/plain,*/*")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                if (form != null) builder.post(form) else builder.get()
                val clientTimed = client.newBuilder()
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(35, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                clientTimed.newCall(builder.build()).execute().use { response ->
                    if (!response.isSuccessful) throw IllegalStateException("网易云接口 HTTP ${response.code}")
                    val text = response.body?.string().orEmpty()
                    val code = runCatching { JSONObject(text).optInt("code", 200) }.getOrDefault(200)
                    if (code == 406) {
                        lastErr = IllegalStateException("网易云接口请求较频繁，请稍后重试")
                        Thread.sleep(1500L * (attempt + 1))
                        return@repeat
                    }
                    return text
                }
            } catch (e: Exception) {
                lastErr = e
                if (attempt < 2) Thread.sleep(800L)
            }
        }
        throw lastErr ?: IllegalStateException("网易云接口请求失败")
    }

    // ---------------------------------------------------------------- 喜马拉雅

    private fun resolveXimalayaRssUrl(initialUrl: String): String {
        var text = initialUrl
        if (text.contains("xima.tv", ignoreCase = true) || !Regex("""/(?:album|sound)/\d+""").containsMatchIn(text)) {
            val resp = runCatching { httpGet(text, maxRetries = 1) }.getOrNull()
            if (resp != null) text = resp.second + "\n" + resp.first
        }
        val albumId = Regex("""/album/(\d+)""").find(text)?.groupValues?.get(1)
            ?: Regex("""[?&]albumId=(\d+)""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
        if (albumId != null) {
            return "https://www.ximalaya.com/album/$albumId.xml"
        }
        val trackId = Regex("""/sound/(\d+)""").find(text)?.groupValues?.get(1)
            ?: Regex("""[?&](?:trackId|soundId)=(\d+)""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
        if (trackId != null) {
            val body = httpGet("https://www.ximalaya.com/revision/track/simple?trackId=$trackId", maxRetries = 1).first
            val data = runCatching { JSONObject(body).optJSONObject("data") }.getOrNull()
            val foundAlbum = data?.optJSONObject("albumInfo")?.optLong("albumId", 0L) ?: 0L
            if (foundAlbum > 0L) return "https://www.ximalaya.com/album/$foundAlbum.xml"
        }
        throw IllegalStateException("未识别到喜马拉雅专辑或声音 ID，请复制完整分享链接")
    }

    // ---------------------------------------------------------------- 荔枝 FM

    private fun lizhiMobileGet(url: String): String {
        val mobileUa = "Mozilla/5.0 (iPhone; CPU iPhone OS 15_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.0 Mobile/15E148 Safari/604.1"
        val req = Request.Builder().url(url).header("User-Agent", mobileUa).header("Referer", "https://m.lizhi.fm").get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("荔枝接口 HTTP ${resp.code}")
            return resp.body?.string().orEmpty()
        }
    }

    private fun fetchLizhiUserVoices(userId: String): Pair<JSONObject, JSONArray> {
        val body = lizhiMobileGet("https://m.lizhi.fm/vodapi/user/$userId?pageNo=1&pageSize=50")
        val root = JSONObject(body)
        val arr = root.optJSONArray("data") ?: throw IllegalStateException("未获取到荔枝电台声音列表")
        val first = arr.optJSONObject(0)?.optJSONObject("userInfo")
        return (first ?: JSONObject()) to arr
    }

    private fun resolveLizhiTarget(initialUrl: String): ResolvedTarget {
        var text = initialUrl
        // 非标准路径时才做跳转解析（荔枝旧网页直接打开可能返回 404，不能依赖网页响应）
        if (!Regex("""/(?:voice/\d+|user/\d+|band/\d+|\d+/\d+)""").containsMatchIn(text)) {
            val resp = runCatching { httpGet(text, maxRetries = 1) }.getOrNull()
            if (resp != null) text = resp.second + "\n" + resp.first
        }
        var bandId = Regex("""[?&]band=(\d+)""").find(text)?.groupValues?.get(1)
            ?: Regex("""/band/(\d+)""").find(text)?.groupValues?.get(1)
        val pairMatch = Regex("""/(\d{2,})/(\d{6,})""").find(text)
        if (bandId == null && pairMatch != null) bandId = pairMatch.groupValues[1]
        var userId = Regex("""/user/(\d+)""").find(text)?.groupValues?.get(1)
        val voiceId = Regex("""/voice/(\d+)""").find(text)?.groupValues?.get(1)
            ?: pairMatch?.groupValues?.get(2)

        if (voiceId != null && (userId == null || bandId == null)) {
            runCatching {
                val body = lizhiMobileGet("https://m.lizhi.fm/vodapi/voice/info/$voiceId")
                val uv = JSONObject(body).optJSONObject("data")?.optJSONObject("userVoice")
                val ui = uv?.optJSONObject("userInfo")
                if (ui != null) {
                    if (bandId == null) bandId = ui.optString("band").takeIf { it.isNotBlank() && it != "0" }
                    if (userId == null) userId = ui.optString("userId").takeIf { it.isNotBlank() }
                }
            }
        }

        if (bandId == null && userId != null) {
            val cached = runCatching { fetchLizhiUserVoices(userId) }.getOrNull()
            val ui = cached?.first
            ui?.optString("band")?.takeIf { it.isNotBlank() && it != "0" }?.let { bandId = it }
        }

        // 1. 优先官方完整 RSS
        val bId = bandId
        if (bId != null) {
            val official = "https://rss.lizhi.fm/rss/$bId.xml"
            val ok = runCatching {
                val xml = httpGet(official, maxRetries = 0).first
                FeedParser.parse(xml)?.items?.isNotEmpty() == true
            }.getOrDefault(false)
            if (ok) return ResolvedTarget(official, isSynthetic = false)
        }

        // 2. 无官方 RSS 时合成最新 50 条主播公开声音
        if (userId != null) {
            return ResolvedTarget(LIZHI_SCHEME + userId, isSynthetic = true)
        }
        throw IllegalStateException("该荔枝播单暂无公开 RSS，请分享其中任意一集「声音」链接后再订阅")
    }

    private fun renderLizhiRss(userId: String): String {
        require(userId.matches(Regex("[0-9]+"))) { "无效的荔枝主播标识" }
        val (ui, arr) = fetchLizhiUserVoices(userId)
        val author = ui.optString("name").ifBlank { "荔枝FM主播" }
        val photo = ui.optString("photo").orEmpty()
        val link = "https://www.lizhi.fm/user/$userId"
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<rss version=\"2.0\" xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\">\n<channel>\n")
        sb.append("<title>").append(xmlEscape(author)).append("</title>\n")
        sb.append("<link>").append(xmlEscape(link)).append("</link>\n")
        sb.append("<description>").append(cdata("荔枝声音主播：$author 的公开声音列表")).append("</description>\n")
        if (photo.isNotBlank()) sb.append("<itunes:image href=\"").append(xmlEscape(photo)).append("\"/>\n")
        sb.append("<itunes:author>").append(xmlEscape(author)).append("</itunes:author>\n")

        var count = 0
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val vi = entry.optJSONObject("voiceInfo") ?: continue
            val rawUrl = entry.optJSONObject("voicePlayProperty")?.optString("trackUrl").orEmpty()
            if (rawUrl.isBlank()) continue
            val audio = rawUrl.replaceFirst("http://", "https://")
            val vid = vi.optString("voiceId").ifBlank { "v_${i}_$userId" }
            val name = vi.optString("name").ifBlank { "第 ${count + 1} 集" }
            val durSec = vi.optLong("duration", 0L).coerceAtLeast(0L)
            val ctime = vi.optLong("createTime", 0L)
            val pubDate = if (ctime > 0) Instant.ofEpochMilli(ctime * 1000L).toString() else ""
            val img = vi.optString("imageUrl").ifBlank { photo }
            val intro = entry.optJSONObject("voiceDetailProperty")?.optString("text").orEmpty()

            sb.append("<item>")
            sb.append("<title>").append(xmlEscape(name)).append("</title>")
            sb.append("<link>").append(xmlEscape("https://www.lizhi.fm/voice/$vid")).append("</link>")
            sb.append("<guid isPermaLink=\"false\">lizhi_").append(xmlEscape(vid)).append("</guid>")
            if (pubDate.isNotBlank()) sb.append("<pubDate>").append(pubDate).append("</pubDate>")
            sb.append("<description>").append(cdata(intro.ifBlank { name })).append("</description>")
            sb.append("<enclosure url=\"").append(xmlEscape(audio)).append("\" length=\"0\" type=\"audio/mpeg\"/>")
            if (durSec > 0) sb.append("<itunes:duration>").append(durSec).append("</itunes:duration>")
            if (img.isNotBlank()) sb.append("<itunes:image href=\"").append(xmlEscape(img)).append("\"/>")
            sb.append("</item>\n")
            count++
        }
        if (count == 0) throw IllegalStateException("该荔枝主播暂未返回可订阅的公开声音")
        sb.append("</channel>\n</rss>")
        return sb.toString()
    }

    // ---------------------------------------------------------------- 通用分享网页兜底

    fun isFanqieHostUrl(url: String): Boolean {
        val h = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return h == "novelfm.com" || h.endsWith(".novelfm.com") ||
            h == "changdunovel.com" || h.endsWith(".changdunovel.com") ||
            h == "fanqienovel.com" || h.endsWith(".fanqienovel.com")
    }

    fun extractTitleFromText(raw: String): String? {
        val book = Regex("""《([^》]{2,60})》""").find(raw)?.groupValues?.get(1)?.trim()
        if (!book.isNullOrBlank()) return cleanSearchTitle(book)
        return null
    }

    fun extractPageTitle(url: String): String? {
        val body = runCatching { httpGet(url, maxRetries = 0).first }.getOrNull() ?: return null
        val og = Regex("""<meta[^>]+(?:property|name)=["'](?:og:title|twitter:title)["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(body)?.groupValues?.get(1)
            ?: Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["'](?:og:title|twitter:title)["']""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1)
        val t = og ?: Regex("""<title[^>]*>(.*?)</title>""", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)?.trim()
        return t?.let { cleanSearchTitle(it) }
    }

    private fun cleanSearchTitle(raw: String): String {
        return raw.replace(Regex("""[-_|—–].*(?:FM|fm|喜马拉雅|荔枝|蜻蜓|网易云|小宇宙|播客|听书|小说).*$"""), "")
            .trim().take(40)
    }

    private fun normTitle(s: String): String = s.lowercase().replace(Regex("""[\s\p{Punct}·•「」《》〈〉【】\[\]()（）—_-]+"""), "")

    /** 在 Apple Podcasts 目录中按作品名检索同名且可解析的官方 RSS 源 */
    fun findPublicRssByTitle(candidates: List<String>): String? {
        val terms = candidates.map { it.trim() }.filter { it.length >= 2 }.distinct().take(2)
        for (term in terms) {
            val u = "https://itunes.apple.com/search?term=" + URLEncoder.encode(term, "UTF-8") +
                "&entity=podcast&country=cn&limit=10"
            val body = runCatching { httpGet(u, maxRetries = 0).first }.getOrNull() ?: continue
            val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: continue
            val targetNorm = normTitle(term)
            if (targetNorm.length < 2) continue
            var best: String? = null
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val name = item.optString("collectionName").trim()
                val feed = item.optString("feedUrl").trim()
                if (feed.isEmpty()) continue
                val nameNorm = normTitle(name)
                val strong = nameNorm == targetNorm || (nameNorm.length >= 3 && targetNorm.length >= 3 && nameNorm.contains(targetNorm))
                if (strong && best == null) best = feed
            }
            if (best != null) {
                val ok = runCatching {
                    FeedParser.parse(httpGet(best, maxRetries = 0).first)?.items?.isNotEmpty() == true
                }.getOrDefault(false)
                if (ok) return best
            }
        }
        return null
    }

    /** 若普通分享网页通过 Open Graph 暴露了直接音频地址，构造单集 RSS XML */
    fun buildOgAudioRss(url: String, pageHtml: String? = null): String? {
        val html = pageHtml ?: runCatching { httpGet(url, maxRetries = 0).first }.getOrNull() ?: return null
        fun meta(prop: String): String? {
            val a = Regex("""<meta[^>]+(?:property|name)=["']""" + Regex.escape(prop) + """["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)
            val b = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']""" + Regex.escape(prop) + """["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)
            return (a ?: b)?.takeIf { it.isNotBlank() }
        }
        val audio = (meta("og:audio:secure_url") ?: meta("og:audio"))?.replace("&amp;", "&") ?: return null
        val fullAudio = if (audio.startsWith("http")) audio else (url.toHttpUrlOrNull()?.resolve(audio)?.toString() ?: return null)
        if (!fullAudio.startsWith("http")) return null
        val title = meta("og:title") ?: "分享的声音"
        val img = meta("og:image").orEmpty()
        val desc = meta("og:description") ?: title
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><rss version=\"2.0\" xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\"><channel>")
        sb.append("<title>").append(xmlEscape(title)).append("</title>")
        sb.append("<link>").append(xmlEscape(url)).append("</link>")
        sb.append("<description>").append(cdata(desc)).append("</description>")
        if (img.isNotBlank()) sb.append("<itunes:image href=\"").append(xmlEscape(img)).append("\"/>")
        sb.append("<item><title>").append(xmlEscape(title)).append("</title><guid isPermaLink=\"false\">").append(xmlEscape(fullAudio)).append("</guid>")
        sb.append("<enclosure url=\"").append(xmlEscape(fullAudio)).append("\" length=\"0\" type=\"audio/mpeg\"/></item></channel></rss>")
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
