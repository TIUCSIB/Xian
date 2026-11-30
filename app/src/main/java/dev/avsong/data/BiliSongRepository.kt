package dev.avsong.data

import dev.avsong.data.remote.AudioStream
import dev.avsong.data.remote.SearchSuggestResponse
import dev.avsong.data.remote.Dash
import dev.avsong.data.remote.HistoryItem
import dev.avsong.data.remote.HistoryResponse
import dev.avsong.data.remote.PlayUrlResponse
import dev.avsong.data.remote.RankResponse
import dev.avsong.data.remote.RcmdResponse
import dev.avsong.data.remote.RelatedResponse
import dev.avsong.data.remote.SearchResponse
import dev.avsong.data.remote.SpiResponse
import dev.avsong.ui.settings.SettingsStore
import dev.avsong.data.remote.VideoItem
import dev.avsong.data.remote.VideoListResponse
import dev.avsong.data.remote.ViewData
import dev.avsong.data.remote.ViewResponse
import dev.avsong.domain.NotLoggedInException
import dev.avsong.domain.PagedResult
import dev.avsong.domain.Song
import dev.avsong.domain.SongRepository
import dev.avsong.domain.formatClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException

/**
 * B 站音乐数据源(匿名,无登录)。单例,UI 与 ExoPlayer resolver 共用。
 *
 * 调用链(实测配方,详见 docs/bilibili-api.md):
 * - spi → buvid3/4 进程缓存(搜索必须带,否则 -412)
 * - 搜索: /x/web-interface/search/type?search_type=video (结果无 cid,标题含 <em> 标签)
 * - 榜单: /x/centralization/interface/music/comprehensive/web/rank
 *   ⚠ 榜单给的 cid 是 music-center 内部 id,与视频真实 cid 不一致(playurl 会 -404),
 *   一律以 view 返回的 cid 为准
 * - 取流: /x/player/playurl?fnval=16&platform=pc → data.dash.audio 按 bandwidth 取最高
 *   (免费 192K=30280)。直链 ~3h 过期 → 播放层用 bili:// scheme + ResolvingDataSource 现取现用
 */
object BiliSongRepository : SongRepository {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private const val baseUrl = "https://api.bilibili.com"

    // ---------- 挂起接口(UI 层) ----------

    override suspend fun search(keyword: String, page: Int): PagedResult<Song> =
        withContext(Dispatchers.IO) {
        val data = searchBlocking(keyword, page)
        PagedResult(
            items = data.result.filter { it.bvid.isNotBlank() }.map { it.toSong() },
            page = page,
            hasMore = page < data.numPages,
        )
    }

    /** 粘贴 BV 号 / av 号 / b23.tv 短链 / 分享链接 → 直接解析成单首(不走搜索接口)。 */
    override suspend fun resolveDirect(query: String): Song? = withContext(Dispatchers.IO) {
        val bvid: String? = findBvid(query)
            ?: findAvNumber(query)?.let { avToBvidBlocking(it.toString()) }
            // b23.tv 短链(手机分享复制的都是它):跟随 302 拿最终 URL,从中抠 BV/av 号
            ?: if (query.contains("b23.tv", ignoreCase = true)) resolveB23ShortLink(query) else null
        bvid?.let { runCatching { viewToSongBlocking(it) }.getOrNull() }
    }

    /** b23.tv 短链解析:GET 跟随重定向到最终 URL,从中提取 BV/av 号。失败返回 null(交给普通搜索)。 */
    private fun resolveB23ShortLink(query: String): String? = runCatching {
        val shortUrl = findB23Link(query)
            ?: "https://b23.tv/" + query.substringAfter("b23.tv/").trim().trimEnd('/', ',')
        val request = Request.Builder().url(shortUrl)
            .header("User-Agent", BiliConstants.UA)
            .header("Referer", BiliConstants.REFERER)
            .get().build()
        BiliHttp.client.newCall(request).execute().use { resp ->
            val finalUrl = resp.request.url.toString()
            findBvid(finalUrl)
                ?: findAvNumber(finalUrl)?.let { avToBvidBlocking(it.toString()) }
        }
    }.getOrNull()

    /**
     * 搜索联想词(s.search.bilibili.com/main/suggest,匿名可用)。
     * 失败返回空列表(联想是锦上添花,绝不能打断主搜索)。
     */
    override suspend fun suggest(keyword: String): List<String> = withContext(Dispatchers.IO) {
        if (keyword.isBlank()) return@withContext emptyList()
        runCatching {
            val url = "https://s.search.bilibili.com/main/suggest?main_ver=v1&term=" +
                java.net.URLEncoder.encode(keyword.trim(), "UTF-8")
            val resp = getJson(url, referer = BiliConstants.REFERER)
            json.decodeFromString<SearchSuggestResponse>(resp)
                .result?.tag?.map { it.value }?.filter { it.isNotBlank() }.orEmpty()
        }.getOrDefault(emptyList())
    }

    /**
     * 搜索页热词(音乐向):取 B 站音乐中心「综合榜」前 N 首的歌名。
     * ⚠ 不要用全站热搜 /x/web-interface/search/square:实测全是电竞/时政新闻(BLG 夺冠…),
     * 对音乐 App 毫无引导价值;音乐榜的 musicTitle 才是能搜到歌的词。
     * 失败/空一律返回空列表 —— 热词只是引导,绝不能打断主搜索。
     */
    suspend fun hotMusicKeywords(limit: Int = 10): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            rankingBlocking(1)
                .map { it.title }
                .filter { it.isNotBlank() }
                .distinct()
                .take(limit)
        }.getOrDefault(emptyList())
    }

    private fun avToBvidBlocking(av: String): String? = runCatching {
        val resp = getJson("$baseUrl/x/web-interface/view?aid=$av", referer = BiliConstants.REFERER)
        json.decodeFromString<ViewResponse>(resp).data?.bvid
    }.getOrNull()

    @Throws(IOException::class)
    private fun viewToSongBlocking(bvid: String): Song {
        val resp = getJson("$baseUrl/x/web-interface/view?bvid=$bvid", referer = "https://www.bilibili.com/video/$bvid")
        val d = json.decodeFromString<ViewResponse>(resp).data ?: throw IOException("view 空")
        return Song(
            bvid = d.bvid.ifBlank { bvid },
            aid = d.aid,
            title = d.title,
            artist = d.owner?.name.orEmpty(),
            coverUrl = d.pic.fixProtocol(),
            durationSec = d.duration,
        )
    }

    override suspend fun getRanking(): List<Song> = withContext(Dispatchers.IO) { rankingBlocking(1) }
    override suspend fun getRankingPage(page: Int): List<Song> =
        withContext(Dispatchers.IO) { rankingBlocking(page) }

    // ---------- 发现:推荐 / 热门 / 排行 / 最近播放 ----------

    override suspend fun getRecommend(): List<Song> = withContext(Dispatchers.IO) {
        ensureBuvid()
        // ⚠ 路径带 wbi 段,但实测匿名无需签名(与 wbi playurl 不同)
        val resp = getJson(
            "$baseUrl/x/web-interface/wbi/index/top/feed/rcmd?ps=20&fresh_type=4",
            referer = BiliConstants.REFERER,
        )
        json.decodeFromString<RcmdResponse>(resp).data?.item.orEmpty().mapNotNull { it.toSong() }
    }

    override suspend fun getPopular(page: Int): PagedResult<Song> = withContext(Dispatchers.IO) {
        ensureBuvid()
        val url = (baseUrl + "/x/web-interface/popular").toHttpUrl().newBuilder()
            .addQueryParameter("pn", page.toString())
            .addQueryParameter("ps", "20")
            .build()
        val resp = getJson(url.toString(), referer = BiliConstants.REFERER)
        val data = json.decodeFromString<VideoListResponse>(resp).data
        PagedResult(
            items = data?.list.orEmpty().mapNotNull { it.toSong() },
            page = page,
            hasMore = data != null && !data.noMore, // no_more=true 才是没有下一页
        )
    }

    /**
     * 相关推荐(相似歌曲电台):一次 40 条,data 裸数组,字段与 view 系同构。
     * 失败返回空列表(电台是锦上添花,调用方据此提示,不打断播放)。
     */
    suspend fun getRelated(bvid: String): List<Song> = withContext(Dispatchers.IO) {
        ensureBuvid()
        runCatching {
            val resp = getJson(
                "$baseUrl/x/web-interface/archive/related?bvid=$bvid",
                referer = "https://www.bilibili.com/video/$bvid",
            )
            json.decodeFromString<RelatedResponse>(resp)
                .data.mapNotNull { it.toSong() }
        }.getOrDefault(emptyList())
    }

    override suspend fun getMusicRanking(): List<Song> = withContext(Dispatchers.IO) {
        ensureBuvid()
        // rid=3 = 音乐区;⚠ 实测本接口只认 rid=0/3,子分区(28/31/59…)一律 -400
        val resp = getJson(
            "$baseUrl/x/web-interface/ranking/v2?rid=3&type=all",
            referer = "https://www.bilibili.com/v/music/",
        )
        json.decodeFromString<VideoListResponse>(resp).data?.list.orEmpty().mapNotNull { it.toSong() }
    }

    override suspend fun getHistory(): List<Song> = withContext(Dispatchers.IO) {
        // ps 上限 30(50 → -400);游标分页本版未做,只取最近一批
        val resp = getJson(
            "$baseUrl/x/web-interface/history/cursor?ps=30&max=0&view_at=0",
            referer = "https://www.bilibili.com/account/history",
        )
        val parsed = json.decodeFromString<HistoryResponse>(resp)
        if (parsed.code == -101) throw NotLoggedInException()
        if (parsed.code != 0) throw IOException("历史记录错误 ${parsed.code}: ${parsed.message}")
        parsed.data?.list.orEmpty().mapNotNull { it.toHistorySong() }
    }

    /**
     * view 系视频条目(推荐/热门/排行同构) → Song。
     * cid 一律不取:播放永远经 bili:// 现取真实 cid,规避「榜单 cid 不可信」陷阱。
     */
    private fun VideoItem.toSong(): Song? {
        if (bvid.isBlank()) return null
        return Song(
            bvid = bvid,
            cid = null,
            aid = aid,
            title = title.stripEmTags().ifBlank { "未知曲目" },
            artist = owner?.name.orEmpty(),
            coverUrl = pic.fixProtocol(),
            durationSec = duration,
        )
    }

    /**
     * 历史条目 → Song。非视频条目(直播/番剧,`history.bvid` 为空)直接丢弃。
     * `progress = -1` 表示没有进度;只有落在 (0, duration) 区间才作为起播位置。
     */
    private fun HistoryItem.toHistorySong(): Song? {
        val bvid = history?.bvid.orEmpty()
        if (bvid.isBlank()) return null
        val pos = progress.coerceAtLeast(0)
        val resumable = pos in 1 until duration
        return Song(
            bvid = bvid,
            cid = null,
            aid = 0, // 历史不带 aid,收藏时经 view 补
            title = title.stripEmTags().ifBlank { "未知曲目" },
            artist = authorName,
            coverUrl = cover.fixProtocol(),
            durationSec = duration,
            resumePositionMs = if (resumable) pos * 1000 else 0,
            progressHint = if (resumable) "听到 ${(pos * 1000).formatClock()}" else null,
        )
    }

    // ---------- 阻塞接口(供 ExoPlayer resolver 在加载线程调用) ----------

    /** 取某视频最高免费音质的音频直链(约 3h 过期,不缓存)。 */
    @Throws(IOException::class)
    fun audioUrlBlocking(bvid: String): String = audioUrlsBlocking(bvid).first()

    /**
     * 取音频直链列表:主 baseUrl 在前、备用 CDN backupUrl 在后(去重、去空)。
     * resolver 在重试时按序换源,抗单点 CDN 失效。
     */
    @Throws(IOException::class)
    fun audioUrlsBlocking(bvid: String): List<String> {
        val cid = viewCidBlocking(bvid)
        val stream = playUrlBlocking(bvid, cid)
        val urls = buildList {
            if (stream.baseUrl.isNotBlank()) add(stream.baseUrl)
            stream.backupUrl.filter { it.isNotBlank() }.forEach { if (it !in this) add(it) }
        }
        if (urls.isEmpty()) throw IOException("无可用音频直链")
        return urls
    }

    @Throws(IOException::class)
    fun viewCidBlocking(bvid: String): Long {
        val resp = getJson("$baseUrl/x/web-interface/view?bvid=$bvid", referer = "https://www.bilibili.com/video/$bvid")
        val data = json.decodeFromString<ViewResponse>(resp).data ?: throw IOException("view 返回空数据")
        return data.cid.takeIf { it > 0 } ?: data.pages.firstOrNull()?.cid ?: throw IOException("无法获取 cid")
    }

    @Throws(IOException::class)
    fun playUrlBlocking(bvid: String, cid: Long): AudioStream {
        // 大会员 + 目标无损:优先 wbi 签名端点(B 站近年把 flac/杜比等大会员流与 wbi 鉴权绑定,
        // 旧端点可能只回普通档)。签名/风控/网络任一失败立即回退旧端点,不阻断普通播放。
        if (BiliHttp.isVipAccount && SettingsStore.state.value.quality == SettingsStore.Quality.LOSSLESS) {
            runCatching { wbiPlayUrlBlocking(bvid, cid) }.getOrNull()?.let { return it }
        }
        val url = (baseUrl + "/x/player/playurl").toHttpUrl().newBuilder()
            .addQueryParameter("bvid", bvid)
            .addQueryParameter("cid", cid.toString())
            .addQueryParameter("fnval", "4048") // 含 FLAC/杜比位域;普通账号仍只回 192K
            .addQueryParameter("fnver", "0")
            .addQueryParameter("fourk", "1")
            .addQueryParameter("platform", "pc")
            .build()
        val resp = getJson(url.toString(), referer = "https://www.bilibili.com/video/$bvid")
        val play = json.decodeFromString<PlayUrlResponse>(resp)
        if (play.code != 0) throw IOException("playurl 错误 ${play.code}: ${play.message}")
        val dash = play.data?.dash ?: throw IOException("无可用音频流(可能需要大会员)")
        return pickStream(dash)
    }

    /** wbi 签名版 playurl(大会员高音质用);密钥来自 nav 的 wbi_img,缓存 12h。 */
    @Throws(IOException::class)
    private fun wbiPlayUrlBlocking(bvid: String, cid: Long): AudioStream {
        val mixinKey = wbiMixinKeyBlocking() ?: throw IOException("wbi 密钥不可用")
        val signed = dev.avsong.data.remote.WbiSign.encWbi(
            mapOf(
                "bvid" to bvid,
                "cid" to cid.toString(),
                "fnval" to "4048",
                "fnver" to "0",
                "fourk" to "1",
                "platform" to "pc",
            ),
            mixinKey,
        )
        val builder = (baseUrl + "/x/player/wbi/playurl").toHttpUrl().newBuilder()
        signed.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        val resp = getJson(builder.build().toString(), referer = "https://www.bilibili.com/video/$bvid")
        val play = json.decodeFromString<PlayUrlResponse>(resp)
        if (play.code != 0) throw IOException("wbi playurl 错误 ${play.code}: ${play.message}")
        val dash = play.data?.dash ?: throw IOException("wbi playurl 无音频流")
        return pickStream(dash)
    }

    @Volatile private var wbiMixinKey: String? = null
    @Volatile private var wbiMixinKeyAtMs: Long = 0

    @Throws(IOException::class)
    private fun wbiMixinKeyBlocking(): String? {
        val now = System.currentTimeMillis()
        wbiMixinKey?.let { if (now - wbiMixinKeyAtMs < 12 * 60 * 60 * 1000L) return it }
        val resp = getJson("$baseUrl/x/web-interface/nav", referer = BiliConstants.REFERER)
        val img = json.decodeFromString<dev.avsong.data.remote.NavResponse>(resp).data?.wbiImg
        val imgKey = img?.imgUrl?.substringAfterLast('/')?.substringBefore('.')
        val subKey = img?.subUrl?.substringAfterLast('/')?.substringBefore('.')
        if (imgKey.isNullOrBlank() || subKey.isNullOrBlank()) return null
        return dev.avsong.data.remote.WbiSign.getMixinKey(imgKey, subKey).also {
            wbiMixinKey = it
            wbiMixinKeyAtMs = now
        }
    }

    /**
     * 取视频直链列表(MV 画面用):优先 avc(兼容性最好),各编码组内取最高档 id
     * (id 越大画质越高:16=360P 32=480P 64=720P 80=1080P,1080P 需登录、更高档需大会员;
     * BiliHttp 自动带登录 Cookie,登录用户自动拿到可用最高档)。
     * 结构与音频一致:主链在前、backup 在后,resolver 轮换取源。
     */
    @Throws(IOException::class)
    fun videoUrlsBlocking(bvid: String, cid: Long): List<String> {
        val url = (baseUrl + "/x/player/playurl").toHttpUrl().newBuilder()
            .addQueryParameter("bvid", bvid)
            .addQueryParameter("cid", cid.toString())
            .addQueryParameter("fnval", "4048")
            .addQueryParameter("fnver", "0")
            .addQueryParameter("fourk", "1")
            .addQueryParameter("platform", "pc")
            .build()
        val resp = getJson(url.toString(), referer = "https://www.bilibili.com/video/$bvid")
        val play = json.decodeFromString<PlayUrlResponse>(resp)
        if (play.code != 0) throw IOException("playurl 错误 ${play.code}: ${play.message}")
        // 每个质量档(id)内 avc 排前(几乎所有设备可硬解),档位从高到低逐档列出
        val streams = (play.data?.dash?.video.orEmpty())
            .filter { it.baseUrl.isNotBlank() }
        val urls = mutableListOf<String>()
        streams.groupBy { it.id }                      // id = 质量档
            .toSortedMap(compareByDescending { it })   // 高档在前,playurl 不给的档自然缺席
            .forEach { (_, group) ->
                // 同档内 avc 优先,再按带宽挑最高
                group.sortedWith(
                    compareByDescending<dev.avsong.data.remote.VideoStream> { it.codecs.startsWith("avc") }
                        .thenByDescending { it.bandwidth },
                ).forEach { s ->
                    urls.add(s.baseUrl)
                    s.backupUrl.filter { it.isNotBlank() }.forEach { b -> if (b !in urls) urls.add(b) }
                }
            }
        if (urls.isEmpty()) throw IOException("无可用视频流")
        return urls
    }

    /**
     * 按用户设置的「默认音质」选流:目标档位没有就取可用档位中最接近(不高于)目标的,
     * 全都没有再取更高档兜底。FLAC 在 dash.flac;LOSSLESS 目标即 flac,拿不到降级到 192K。
     * (设置项在 SettingsStore;repository 是 object 单例,直接读它的内存流避免层层传参)
     */
    private fun pickStream(dash: Dash): AudioStream {
        val flac = dash.flac?.audio?.takeIf { it.baseUrl.isNotBlank() }
        val dolby = dash.dolby?.audio?.maxByOrNull { it.bandwidth }?.takeIf { it.baseUrl.isNotBlank() }
        val regular = dash.audio.filter { it.baseUrl.isNotBlank() }
        val quality = SettingsStore.state.value.quality
        val picked = pickAudioStream(flac, dolby, regular, quality)
        if (dev.avsong.BuildConfig.DEBUG) {
            // 排查「大会员仍走 192K」:一眼看出响应里到底有没有 flac/dolby,以及最终选的档位
            android.util.Log.d(
                "BiliAudio",
                "quality=$quality flac=${flac?.id} dolby=${dolby?.id} " +
                    "regular=${regular.map { it.id }} -> picked=${picked.id}",
            )
        }
        return picked
    }

    // ---------- 搜索 / 榜单 ----------

    @Throws(IOException::class)
    private fun searchBlocking(keyword: String, page: Int): dev.avsong.data.remote.SearchData {
        ensureBuvid()
        val url = (baseUrl + "/x/web-interface/search/type").toHttpUrl().newBuilder()
            .addQueryParameter("search_type", "video")
            .addQueryParameter("keyword", keyword)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("page_size", "30")
            .addQueryParameter("platform", "pc")
            .build()
        val resp = getJson(url.toString(), referer = "https://search.bilibili.com/")
        return json.decodeFromString<SearchResponse>(resp).data ?: throw IOException("搜索返回空数据")
    }

    private fun dev.avsong.data.remote.SearchItem.toSong() = Song(
        bvid = bvid,
        cid = null, // 搜索结果不含 cid,播放时经 bili:// 现取
        aid = aid, // 收藏操作要用
        title = title.stripEmTags(),
        artist = author,
        coverUrl = pic.fixProtocol(),
        durationSec = parseDuration(duration),
    )

    @Throws(IOException::class)
    private fun rankingBlocking(pageNum: Int): List<Song> {
        ensureBuvid()
        val resp = getJson(
            "$baseUrl/x/centralization/interface/music/comprehensive/web/rank?pn=$pageNum",
            referer = "https://music.bilibili.com/pc/music-center",
        )
        val list = json.decodeFromString<RankResponse>(resp).data?.list.orEmpty()
        return list.mapNotNull { item ->
            if (item.bvid.isBlank()) return@mapNotNull null
            Song(
                bvid = item.bvid,
                cid = item.cid.toLongOrNull(), // ⚠ 榜单 cid 不可信,仅展示用
                aid = item.aid.toLongOrNull() ?: 0L,
                title = item.musicTitle.ifBlank { "未知曲目" },
                artist = item.author,
                coverUrl = item.cover.fixProtocol(),
                // 行尾时长用关联稿件时长兜底;条目自身无时长字段
                durationSec = item.related_archive?.duration ?: 0,
            )
        }
    }

    // ---------- buvid / HTTP ----------

    private fun ensureBuvid() {
        if (BiliHttp.buvid3 != null) return
        val resp = getJson("$baseUrl/x/frontend/finger/spi")
        val data = json.decodeFromString<SpiResponse>(resp).data ?: return
        BiliHttp.buvid3 = data.b3
        BiliHttp.buvid4 = data.b4
    }

    private fun getJson(url: String, referer: String? = null): String {
        val request = Request.Builder()
            .url(url)
            .apply { if (referer != null) header("Referer", referer) }
            .get()
            .build()
        BiliHttp.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} $url")
            return response.body?.string() ?: throw IOException("空响应体")
        }
    }
}

// ---------- 小工具 ----------

/** 搜索标题含 <em class="keyword">高亮标签,剥离。 */
private fun String.stripEmTags(): String = replace(Regex("<[^>]+>"), "")

/** //i0.hdslb.com/... → https://i0.hdslb.com/... */
private fun String.fixProtocol(): String? = when {
    isBlank() -> null
    startsWith("//") -> "https:$this"
    startsWith("http://") -> replaceFirst("http://", "https://")
    else -> this
}

/** "3:46" / "1:02:03" → 秒 */
internal fun parseDuration(s: String): Long {
    val parts = s.split(":").mapNotNull { it.toLongOrNull() }
    return when (parts.size) {
        2 -> parts[0] * 60 + parts[1]
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        else -> 0
    }
}

/** 从任意文本(PV 号/分享文案/URL)里抠 BV 号;找不到返回 null。 */
internal fun findBvid(text: String): String? =
    Regex("BV[0-9A-Za-z]{10}").find(text)?.value

/** 抠 av 号(忽略大小写);找不到返回 null。 */
internal fun findAvNumber(text: String): Long? =
    Regex("av(\\d+)", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.get(1)?.toLongOrNull()

/** 抠 b23.tv 短链(分享文案里常混中文/emoji);找不到返回 null。 */
internal fun findB23Link(text: String): String? =
    Regex("https?://b23\\.tv/\\S+").find(text)?.value

/**
 * 选流核心(纯函数,单测覆盖):目标档位不可用时取不高于目标的最高档,全都没有再兜底最高档;
 * LOSSLESS 目标优先 flac→dolby→常规最高。
 */
internal fun pickAudioStream(
    flac: AudioStream?,
    dolby: AudioStream?,
    regular: List<AudioStream>,
    quality: SettingsStore.Quality,
): AudioStream {
    val usable = regular.filter { it.baseUrl.isNotBlank() }
    val best = usable.maxByOrNull { it.bandwidth }
    if (quality == SettingsStore.Quality.LOSSLESS) {
        flac?.takeIf { it.baseUrl.isNotBlank() }?.let { return it }
        dolby?.takeIf { it.baseUrl.isNotBlank() }?.let { return it }
        return best ?: throw IOException("无可用音频流(可能需要大会员)")
    }
    if (usable.isEmpty()) throw IOException("无可用音频流(可能需要大会员)")
    val target = quality.id
    // 用户指定档位精确命中(192K=30280 的 id 就是档位)
    return usable.firstOrNull { it.id == target }
        // 目标不可用:取 id 不高于目标里的最高档,再兜底最高档
        ?: usable.filter { it.id <= target }.maxByOrNull { it.id }
        ?: best!!
}
