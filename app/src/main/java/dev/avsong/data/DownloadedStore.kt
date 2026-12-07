package dev.avsong.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

/**
 * 一条已下载记录。fileName 是应用私有 MUSIC 目录下的文件名(带 bvid 前缀,天然去重键);
 * bvid 保留原视频 id —— 播放走 Song(audioUrl=file://…) 时 mediaId 仍是 bvid,
 * 收藏/歌词/历史链路全部照常工作。
 */
@Serializable
data class DownloadedTrack(
    val bvid: String,
    val title: String,
    val artist: String,
    val coverUrl: String?,
    val fileName: String,
    val durationSec: Long = 0,
    val sizeBytes: Long = 0,
    val downloadedAt: Long = 0,
)

/**
 * 合并下载记录:[incoming] 按 bvid 覆盖同名旧记录并置顶,其余保持原有顺序。
 * 纯函数,便于 JVM 单测验证并发完成时的「不互相覆盖」语义。
 */
internal fun mergeDownloadedTracks(
    existing: List<DownloadedTrack>,
    incoming: List<DownloadedTrack>,
): List<DownloadedTrack> {
    val incomingIds = incoming.map { it.bvid }.toSet()
    return incoming + existing.filterNot { it.bvid in incomingIds }
}

/**
 * 已下载歌曲的元数据持久化(DataStore JSON 列表,最新在前,按 bvid 去重)。
 * 音频文件本身在 getExternalFilesDir(MUSIC)(应用私有,卸载即清);这里只存「哪首下了/叫什么/多大」。
 * load() 自愈:文件被系统/用户清掉后剔除条目;scanOrphans() 把「有文件无元数据」的旧下载
 * (文件名带 bvid 前缀之前的历史文件、或元数据写失败的文件)以文件名兜底合成条目,不丢歌。
 */
class DownloadedStore(context: Context) {

    private val appContext = context.applicationContext
    private val datastore = appContext.downloadedDataStore
    private val _state = MutableStateFlow<List<DownloadedTrack>>(emptyList())
    val state: StateFlow<List<DownloadedTrack>> = _state.asStateFlow()

    /**
     * 读-改-写整体互斥:多首下载并发完成时,若各自基于旧 _state 拼列表再整体写回,
     * 后写者会抹掉先写者(只剩最后一首)。DataStore.edit 本身串行,但救不了编辑前
     * 已算好的旧列表。这里把「读当前列表→合并→写回」包进同一把锁。
     */
    private val writeMutex = Mutex()

    /** 下载/播放共用的落盘目录(与 MainViewModel.downloadSong 同一处)。 */
    fun musicDir(): File? =
        appContext.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC)

    fun fileOf(track: DownloadedTrack): File? = musicDir()?.resolve(track.fileName)

    /** 下载时落盘的本地封面(旧记录可能没有)。 */
    fun coverFileOf(bvid: String): File? =
        File(appContext.filesDir, "covers/$bvid.jpg").takeIf { it.exists() && it.length() > 0 }

    /** 展示用封面:本地优先,旧记录回退远程 URL(离线时可能看不到)。 */
    fun coverFor(track: DownloadedTrack): String? =
        coverFileOf(track.bvid)?.let { android.net.Uri.fromFile(it).toString() } ?: track.coverUrl

    suspend fun load() = writeMutex.withLock {
        val raw = datastore.data.first()[KEY] ?: return@withLock
        val list = runCatching {
            json.decodeFromString(ListSerializer(DownloadedTrack.serializer()), raw)
        }.getOrDefault(emptyList())
        // 自愈:文件已不在(手动清存储/清理工具)的条目剔除
        _state.value = list.filter { fileOf(it)?.exists() == true }
    }

    suspend fun add(track: DownloadedTrack) = writeMutex.withLock {
        persist(mergeDownloadedTracks(_state.value, listOf(track)))
    }

    /** 删除记录 + 磁盘文件(音频 + 本地封面);返回是否删掉了音频文件(供 UI 反馈)。 */
    suspend fun remove(bvid: String): Boolean = writeMutex.withLock {
        val track = _state.value.firstOrNull { it.bvid == bvid } ?: return@withLock false
        val deleted = fileOf(track)?.takeIf { it.exists() }?.delete() ?: true
        coverFileOf(bvid)?.delete()
        persist(_state.value.filterNot { it.bvid == bvid })
        deleted
    }

    /**
     * 与磁盘同步(下载页打开时调用):
     * 1) 剪除「有元数据无文件」的条目(用户/清理工具外部删过文件,「我的」页计数才不会虚高);
     * 2) 补「有文件无元数据」的孤儿(改动前的旧下载、或元数据写失败的文件),以文件名兜底合成条目。
     * 文件名约定 `<bvid>_<标题>.m4a`(bvid 以 BV/av 开头);不合约定的(历史遗留纯标题名)
     * 用整个文件名当 bvid 兜底 —— 反正 mediaId 只要唯一即可,离线播放不依赖它是真 bvid。
     */
    suspend fun scanOrphans() = writeMutex.withLock {
        val dir = musicDir() ?: return@withLock
        // 先剪失效
        val alive = _state.value.filter { fileOf(it)?.exists() == true }
        if (alive.size != _state.value.size) persist(alive)
        val known = alive.map { it.fileName }.toSet()
        val orphans = dir.listFiles { f -> f.isFile && (f.name.endsWith(".m4a") || f.name.endsWith(".mp4") || f.name.endsWith(".mka")) }
            ?.filter { it.name !in known }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        if (orphans.isEmpty()) return@withLock
        val made = orphans.map { f ->
            val stem = f.name.substringBeforeLast('.')
            val head = stem.substringBefore('_')
            val isBvid = head.startsWith("BV", ignoreCase = true) || head.startsWith("av", ignoreCase = true)
            val bvid = if (isBvid) head else stem
            DownloadedTrack(
                bvid = bvid,
                title = if (isBvid) stem.substringAfter('_').ifBlank { stem } else stem,
                artist = "",
                coverUrl = coverFileOf(bvid)?.let { android.net.Uri.fromFile(it).toString() },
                fileName = f.name,
                sizeBytes = f.length(),
                downloadedAt = f.lastModified(),
            )
        }
        persist(mergeDownloadedTracks(_state.value, made))
    }

    private suspend fun persist(list: List<DownloadedTrack>) {
        _state.value = list
        datastore.edit {
            it[KEY] = json.encodeToString(ListSerializer(DownloadedTrack.serializer()), list)
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private companion object {
        val Context.downloadedDataStore by preferencesDataStore(name = "downloaded")
        val KEY = stringPreferencesKey("tracks")
    }
}
