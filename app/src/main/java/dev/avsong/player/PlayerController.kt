package dev.avsong.player

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * UI 与 MusicService 之间的桥接层。
 *
 * 连接 MediaController 是异步的(在 IO 线程等待),绝不在主线程阻塞;
 * 控制指令通过内部 scope 异步下发;状态经 [playerState] 流推送给 Compose。
 */
class PlayerController(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var controller: MediaController? = null

    /** 连接建立互斥:快速连点时多个协程同时到这里,只建一个 controller,多余的泄漏连接(体检 P2)。 */
    private val connectMutex = Mutex()

    /** 挂起直到 controller 就绪(首次会绑定服务)。不阻塞调用线程。 */
    private suspend fun controller(): MediaController = withContext(Dispatchers.IO) {
        controller?.let { if (it.isConnected) return@withContext it }
        connectMutex.withLock {
            controller?.let { if (it.isConnected) return@withLock it }
            val token = SessionToken(context, ComponentName(context, MusicService::class.java))
            val ctrl = MediaController.Builder(context, token).buildAsync().get()
            controller = ctrl
            ctrl
        }
    }

    /** 未连接时的指令闸门:并发 launch 的调度顺序不保证,快速连点(播放/切歌)会乱序下发。 */
    private val commandMutex = Mutex()

    /** 已连接时同步执行,未连接则异步排队执行(排队路径按到达顺序串行)。 */
    private inline fun withController(crossinline block: (MediaController) -> Unit) {
        val ctrl = controller
        if (ctrl != null && ctrl.isConnected) {
            block(ctrl)
        } else {
            scope.launch { commandMutex.withLock { block(controller()) } }
        }
    }

    /**
     * 播放代次:每次「换队」(playQueue)或清空自增。后台渐进补全循环靠它判断
     * 用户是否已经切到别的播放/清空队列——变了就放弃补全,别把上一个歌单的剩余页
     * 追加进新队列。读取方在换队后捕获 [session] 快照比对。
     */
    private var _session = 0
    val session: Int get() = _session

    /**
     * 整队入列并播放。[startPositionMs] 用于「最近播放」续播:
     * setMediaItems 第三参就是起播位置,比 prepare 后再 seek 更稳(不会先闪一下 0 位置)。
     */
    fun playQueue(
        items: List<MediaItem>,
        startIndex: Int = 0,
        startPositionMs: Long = 0L,
        shuffle: Boolean? = null,
        repeatMode: Int? = null,
    ): Int {
        // 先预留代次,再异步连接/下发 MediaController 命令。调用方随后读取 session
        // 时拿到的就是这次换队的 token,不会因首次连接尚未完成而读到旧值。
        val session = ++_session
        withController { ctrl ->
            repeatMode?.let { ctrl.repeatMode = it }
            shuffle?.let { ctrl.shuffleModeEnabled = it }
            ctrl.setMediaItems(items, startIndex, startPositionMs)
            ctrl.prepare()
            ctrl.play()
        }
        return session
    }

    fun playPause() = withController { ctrl ->
        if (ctrl.isPlaying) ctrl.pause() else ctrl.play()
    }

    /** 只暂停(睡眠定时到点用:不能 toggle,否则恰好处于暂停时会变成起播)。 */
    fun pause() = withController { it.pause() }

    fun seekTo(positionMs: Long) = withController { it.seekTo(positionMs) }

    /**
     * seek 并起播(歌词选句用):暂停态下点/选某句歌词,用户意图是「从这句开始听」,
     * 只 seek 不 play 会停在原地不动(用户报的 bug)。进度条拖动不走这里——
     * 暂停态拖进度条不自动播是通行行为。
     */
    fun seekToAndPlay(positionMs: Long) = withController { ctrl ->
        if (ctrl.playbackState == Player.STATE_IDLE) ctrl.prepare()
        ctrl.seekTo(positionMs)
        ctrl.play()
    }
    fun skipToNext() = withController { it.seekToNext() }
    fun skipToPrevious() = withController { it.seekToPrevious() }

    /**
     * 强制切到上一首(不重启当前曲)。播放页右滑手势用:
     * 硬件/UI 的「上一首」按 Media3 语义在播放超过 3s 时会先回开头,手势用户期望直接换歌。
     */
    fun skipToPreviousItem() = withController { it.seekToPreviousMediaItem() }

    /** 出错后重试(重新 prepare,会再次走 bili:// resolver 取新直链)。 */
    fun retry() = withController { ctrl ->
        ctrl.prepare()
        ctrl.play()
    }

    /** 跳到队列第 index 首并播放。 */
    fun playAt(index: Int) = withController { ctrl ->
        if (index in 0 until ctrl.mediaItemCount) {
            ctrl.seekTo(index, 0L)
            ctrl.play()
        }
    }

    /** 从队列移除第 index 首;移除当前播放项时 ExoPlayer 自动前移。 */
    fun removeAt(index: Int) = withController { ctrl ->
        if (index in 0 until ctrl.mediaItemCount) {
            ctrl.removeMediaItem(index)
        }
    }

    /**
     * 把第 from 首移动到 to 位置。
     * Media3 的 moveMediaItem 会自动保持"当前播放项"不变(内部调整索引),
     * 因此无需手动 seekTo——额外 seek 反而会导致跳歌(实测踩过)。
     */
    fun moveItem(from: Int, to: Int) = withController { ctrl ->
        val count = ctrl.mediaItemCount
        if (from in 0 until count && to in 0 until count && from != to) {
            ctrl.moveMediaItem(from, to)
        }
    }

    /**
     * 把当前播放项追加到队尾(不改动播放位置,只让这首歌稍后再来一遍)。
     * MediaItem 是不可变值,直接复制同一实例入队即可。
     */
    fun appendCurrentToQueue() = withController { ctrl ->
        ctrl.currentMediaItem?.let { ctrl.addMediaItem(it) }
    }

    /**
     * 「下一首播放」:插到当前曲后面,不打断播放、不动队列其余部分。
     * 队列为空时退化为单曲入列起播(与 playFromHistory 空队分支一致)。
     * 已在队列时移到当前曲后面、就是当前曲时不动——重复插入会堆出一串一模一样的歌(用户反馈);
     * 这两种情况经 [onAlreadyQueued] 通知调用方,不再按「已插入」提示。
     */
    fun playNext(item: MediaItem, onAlreadyQueued: (isCurrent: Boolean) -> Unit = {}) = withController { ctrl ->
        val existing = (0 until ctrl.mediaItemCount).indexOfFirst {
            ctrl.getMediaItemAt(it).mediaId == item.mediaId
        }
        when {
            existing < 0 -> {
                if (ctrl.mediaItemCount == 0) {
                    ctrl.setMediaItems(listOf(item), 0, 0L)
                    ctrl.prepare()
                    ctrl.play()
                } else {
                    ctrl.addMediaItem(ctrl.currentMediaItemIndex + 1, item)
                }
            }
            existing == ctrl.currentMediaItemIndex -> onAlreadyQueued(true)
            else -> {
                // 先摘后插,插入点按摘除后的索引算;Media3 移除非当前项不会动当前播放
                ctrl.removeMediaItem(existing)
                ctrl.addMediaItem(ctrl.currentMediaItemIndex + 1, item)
                onAlreadyQueued(false)
            }
        }
    }

    /** 「加入队列」:追加到队尾,不改动播放位置;已在队列不重复添加([onDuplicate] 通知调用方)。 */
    fun addToQueue(item: MediaItem, onDuplicate: () -> Unit = {}) = withController { ctrl ->
        val exists = (0 until ctrl.mediaItemCount).any {
            ctrl.getMediaItemAt(it).mediaId == item.mediaId
        }
        if (exists) onDuplicate() else ctrl.addMediaItem(ctrl.mediaItemCount, item)
    }

    /**
     * 「点歌即播,不换队」:插到当前曲后面并立即播放,队列其余部分原样保留。
     * 已在队列则直接跳过去播(不重复入列);空队列退化为单曲起播。
     * 点的就是当前曲时 = 切换暂停/续播(与首页精选卡一致),不从头重播。
     */
    fun playNow(item: MediaItem) = withController { ctrl ->
        val existing = (0 until ctrl.mediaItemCount).firstOrNull {
            ctrl.getMediaItemAt(it).mediaId == item.mediaId
        }
        when {
            existing == ctrl.currentMediaItemIndex && ctrl.currentMediaItem != null -> {
                if (ctrl.isPlaying) ctrl.pause() else ctrl.play()
            }
            existing != null -> {
                ctrl.seekTo(existing, 0L)
                ctrl.play()
            }
            ctrl.mediaItemCount == 0 -> {
                ctrl.setMediaItems(listOf(item), 0, 0L)
                ctrl.prepare()
                ctrl.play()
            }
            else -> {
                val target = ctrl.currentMediaItemIndex + 1
                ctrl.addMediaItem(target, item)
                ctrl.seekTo(target, 0L)
                ctrl.play()
            }
        }
    }

    /**
     * 历史回放:曲子已在队列则跳播(不重复入列);队列空则单曲入列;
     * 否则追加到队尾起播 —— 不打乱现有队列。
     */
    fun playFromHistory(item: MediaItem) = withController { ctrl ->
        val idx = (0 until ctrl.mediaItemCount).firstOrNull {
            ctrl.getMediaItemAt(it).mediaId == item.mediaId
        }
        when {
            idx != null -> {
                ctrl.seekTo(idx, 0L)
                ctrl.play()
            }
            ctrl.mediaItemCount == 0 -> {
                ctrl.setMediaItems(listOf(item), 0, 0L)
                ctrl.prepare()
                ctrl.play()
            }
            else -> {
                ctrl.addMediaItem(ctrl.mediaItemCount, item)
                ctrl.seekTo(ctrl.mediaItemCount - 1, 0L)
                ctrl.play()
            }
        }
    }

    /** 抽屉模式条的三态显式设置(循环/单曲/随机),不走 toggle。 */
    fun setRepeatMode(mode: Int) = withController { it.repeatMode = mode }
    fun setShuffle(enabled: Boolean) = withController { it.shuffleModeEnabled = enabled }

    /** 倍速播放(Media3 原生支持;常速=1.0f)。 */
    fun setPlaybackSpeed(speed: Float) = withController { it.setPlaybackSpeed(speed) }

    /** 一键清空播放队列:同时停止播放(mini 条随 currentMediaId 置空消失);自增 session 中止在跑的补全。 */
    fun clearQueue() {
        _session++ // 同步递增,补全循环能立刻看到中止信号
        withController { it.clearMediaItems() }
    }

    /**
     * 批量追加到队尾(合集/歌单的渐进补全用;不打断当前播放)。
     * **按 mediaId 去重**:补全循环可能跨页面并发,重复追加会把队列撑爆
     * (实测 978 首的合集队列涨到 1716 且一路增长)。显式「加入队列」走 addToQueue,不受此限制。
     */
    fun appendSongsToQueue(items: List<MediaItem>) = withController { ctrl ->
        if (items.isEmpty()) return@withController
        val existing = HashSet<String>(ctrl.mediaItemCount * 2)
        for (i in 0 until ctrl.mediaItemCount) {
            existing += ctrl.getMediaItemAt(i).mediaId
        }
        val fresh = items.distinctBy { it.mediaId }.filterNot { it.mediaId in existing }
        if (fresh.isNotEmpty()) ctrl.addMediaItems(ctrl.mediaItemCount, fresh)
    }

    /** 同步采样进度:仅在已连接时有值,否则 0(供 UI ticker 使用)。 */
    fun currentPosition(): Long =
        controller?.takeIf { it.isConnected }?.currentPosition?.coerceAtLeast(0) ?: 0L

    /** 当前媒体总时长(ms);未连接或未知返回 0。 */
    fun duration(): Long =
        controller?.takeIf { it.isConnected }?.duration?.coerceAtLeast(0) ?: 0L

    /**
     * MV 画面开/关。
     * ⚠ 必须走自定义 session command,**不能**在 controller 侧 replaceMediaItem:
     * MediaController 跨 binder 拿到的 MediaItem 不带 localConfiguration(uri 是 session
     * 私有数据,实测恒 null),拿不到 bvid 就静默失效——表现为「点了没反应」。
     * 命令在 MusicService 侧执行,那边能看到完整 uri;结果经 [onResult] 回传。
     */
    fun toggleVideo(onResult: (Boolean) -> Unit = {}) {
        scope.launch {
            // sendCustomCommand 必须主线程(controller 绑定主线程,IO 调用直接 IllegalStateException);
            // future.get() 是阻塞操作,切 IO 等结果
            val future = controller().sendCustomCommand(
                androidx.media3.session.SessionCommand(MusicService.COMMAND_TOGGLE_VIDEO, android.os.Bundle.EMPTY),
                android.os.Bundle.EMPTY,
            )
            val result = withContext(Dispatchers.IO) { runCatching { future.get() }.getOrNull() }
            onResult(result?.extras?.getBoolean(MusicService.EXTRA_IS_VIDEO) ?: false)
        }
    }

    /** 给播放页挂/摘画面 surface(摘传 null)。MediaController 支持 surface 命令透传。 */
    fun setVideoSurface(surface: android.view.Surface?) = withController { it.setVideoSurface(surface) }

    /**
     * 音质设置变更后重载当前曲:service 侧「移除+原位插回」换一个新 MediaSource,
     * 强制走 resolver 按新音质重新取链(旧源已缓存直链,不会自己重取)。
     * 离线曲/无当前曲时为 false,不影响播放。
     */
    fun reloadCurrentItem(onResult: (Boolean) -> Unit = {}) {
        scope.launch {
            val future = controller().sendCustomCommand(
                androidx.media3.session.SessionCommand(MusicService.COMMAND_RELOAD_CURRENT, android.os.Bundle.EMPTY),
                android.os.Bundle.EMPTY,
            )
            val result = withContext(Dispatchers.IO) { runCatching { future.get() }.getOrNull() }
            onResult(result?.extras?.getBoolean(MusicService.EXTRA_RELOADED) ?: false)
        }
    }

    fun release() {
        controller?.release()
        controller = null
    }

    /**
     * 持续监听播放器事件,以 [PlayerState] 流推送给 UI。
     * 协程作用域消亡时自动移除 listener。
     */
    fun playerState(): Flow<PlayerState> = callbackFlow {
        val ctrl = controller()
        // 队列快照缓存:每次播放事件都重建整条队列太贵(978 首 = 978 次跨 binder 读取)。
        // 只有时间线/随机顺序变化才失效;进度、缓冲、播放态等事件复用同一份 list。
        var cachedQueue: List<QueueEntry>? = null
        fun emit() {
            val state = ctrl.toState(cachedQueue)
            if (cachedQueue == null) cachedQueue = state.queue
            trySend(state)
        }
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    )
                ) {
                    cachedQueue = null
                }
                emit()
            }

            // 视频尺寸变化(切 MV 源/切歌)单独推一次:onEvents 的 toState 里 videoSize
            // 也在读,但尺寸事件可能不触发任何其它事件,单独兜一下
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                emit()
            }
        }
        ctrl.addListener(listener)
        emit()
        awaitClose { ctrl.removeListener(listener) }
    }
}

data class PlayerState(
    val currentMediaId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val artworkUri: String? = null,
    val isPlaying: Boolean = false,
    /** 正在缓冲(取链/加载中,STATE_BUFFERING):插播等待反馈用,迷你条播放键换成转圈。 */
    val isBuffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    /** 播放错误(如 bili:// 取链失败);null 表示无错误。 */
    val error: String? = null,
    /** 当前队列快照(含当前项);供队列页渲染。 */
    val queue: List<QueueEntry> = emptyList(),
    val currentIndex: Int = -1,
    /**
     * 下一首的封面(供播放页预取)。取 ExoPlayer 的 nextMediaItemIndex——
     * 它已经算过 shuffle/repeat,**不能自己用 currentIndex+1**(随机播放时那是错的)。
     */
    val nextArtworkUri: String? = null,
    /** 当前视频帧宽高(0=无视频/未知)。MV 态下按此比例铺 SurfaceView,非 16:9 源不再压扁。 */
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /**
     * 当前曲是否 MV(视频)源。service 切换时写进 item 的 MediaMetadata.extras,
     * controller 跨 binder 回读 —— UI 的 MV 开关/画面层以此为准,不做本地记忆。
     */
    val isVideo: Boolean = false,
    /**
     * 是否还有下一首(算过 repeat/shuffle)。播放失败时 UI 据此决定是否让 service 自动跳过:
     * 有下一首 = service 会自愈,不再弹「重试」Snackbar 抢戏。
     */
    val hasNext: Boolean = false,
)

/** 队列里的一项(仅展示字段)。 */
data class QueueEntry(
    val mediaId: String,
    val title: String,
    val artist: String,
    val artworkUri: String?,
)

internal fun MediaController.toState(cachedQueue: List<QueueEntry>? = null): PlayerState {
    val item: MediaItem? = currentMediaItem
    val meta: MediaMetadata = item?.mediaMetadata ?: MediaMetadata.EMPTY
    val queue = cachedQueue ?: (0 until mediaItemCount).map { i ->
        val m = getMediaItemAt(i)
        val md = m.mediaMetadata
        QueueEntry(
            mediaId = m.mediaId ?: "",
            title = md.title?.toString().orEmpty(),
            artist = md.artist?.toString().orEmpty(),
            artworkUri = md.artworkUri?.toString(),
        )
    }
    return PlayerState(
        currentMediaId = item?.mediaId,
        title = meta.title?.toString(),
        artist = meta.artist?.toString(),
        artworkUri = meta.artworkUri?.toString(),
        isPlaying = isPlaying,
        isBuffering = playbackState == Player.STATE_BUFFERING,
        positionMs = currentPosition.coerceAtLeast(0),
        // 新源 prepare 完之前 ExoPlayer 的 duration 是 C.TIME_UNSET/0,切歌瞬间会闪 00:00;
        // 用 MediaItem extras 里携带的歌曲时长兜底(见 Song.toMediaItem)
        durationMs = when {
            duration > 0 -> duration
            else -> meta.extras?.getLong(dev.avsong.ui.META_DURATION_SEC, 0L)?.times(1000) ?: 0L
        },
        shuffleEnabled = shuffleModeEnabled,
        repeatMode = repeatMode,
        error = playerError?.cause?.message ?: playerError?.message,
        queue = queue,
        currentIndex = currentMediaItemIndex,
        nextArtworkUri = nextMediaItemIndex
            .takeIf { it in 0 until mediaItemCount }
            ?.let { getMediaItemAt(it).mediaMetadata.artworkUri?.toString() },
        // MV 视频帧尺寸:播放页按真实比例铺 SurfaceView(非 16:9 源不压扁)
        videoWidth = videoSize.width,
        videoHeight = videoSize.height,
        // MV 态:controller 侧读不到 item.uri(trap 17),靠 service 切换时写进 metadata extras 的标记
        isVideo = meta.extras?.getBoolean(MusicService.EXTRA_IS_VIDEO) == true,
        hasNext = hasNextMediaItem(),
    )
}
