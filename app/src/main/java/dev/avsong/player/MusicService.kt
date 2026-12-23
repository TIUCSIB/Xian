package dev.avsong.player

import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import dev.avsong.ui.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 播放服务:Media3 托管通知栏、锁屏、蓝牙/线控,无需手写 MediaStyle 通知。
 * 额外职责:播放现场持久化(队列 bvid + 进度 + 模式),进程重启后恢复。
 *
 * 交叉淡入淡出:Media3 1.11.1 没有可用的 crossfade API(全量扫过 aar 确认),
 * 这里手写——曲末按设置时长(0=关闭)起音量渐弱,自动切到下一首后 [FADE_IN_MS] 渐强;
 * 手动切歌/暂停/拖动进度一律立刻回满音量,不做淡入淡出(用户主动操作要即时反馈)。
 *
 * 错误自愈:稿件删除/地区限制/取流失败时自动跳下一首(B 站队列里坏歌很常见);
 * 断网则原地等待网络恢复后重试,不把整条队列跳空。
 */
class MusicService : MediaSessionService() {

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private lateinit var store: PlaybackPersistenceStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fadeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // 淡入淡出:monitor 每次开播重启,靠这几条状态串联「渐弱→切歌→渐强」
    private var fadeJob: Job? = null
    private var fadeInJob: Job? = null
    private var crossfadeFrom: MediaItem? = null

    // 播放错误自愈:连续失败计数(READY 后清零)+ 延迟跳过任务 + 网络回调
    private var errorSkipJob: Job? = null
    private var consecutiveSkips = 0
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // 节流:两次保存至少间隔 3s,避免频繁写盘
    private var lastSaveElapsed = 0L

    // 恢复现场进行中:期间 saveSnapshot 不落盘(见 saveSnapshot 注释)。写入方分布在主线程与恢复协程的兜底路径(IO),@Volatile 保证跨线程可见性
    @Volatile private var restoring = false
    private var periodicSaveJob: Job? = null
    private var restoreJob: Job? = null
    private var restoreGuardJob: Job? = null
    @Volatile private var destroyed = false
    @Volatile private var latestSnapshotVersion = 0L
    // 事件、定时器和 onDestroy 可能同时提交快照,串行化避免旧快照覆盖新快照。
    private val snapshotMutex = Mutex()

    override fun onCreate() {
        super.onCreate()
        store = PlaybackPersistenceStore(this)

        val exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(biliMediaSourceFactory(this))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        val session = MediaSession.Builder(this, exoPlayer)
            .setSessionActivity(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, dev.avsong.MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setCallback(
                object : MediaSession.Callback {
                    // 声明自定义命令:controller 侧 sendCustomCommand 只放行这里列出的。
                    // ⚠ 用 AcceptedResultBuilder(playerCommands 走默认全集);手写 accept()
                    // 覆盖 availablePlayerCommands 曾把 session actions 压到只剩 128(播放键失灵)。
                    override fun onConnect(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo,
                    ): androidx.media3.session.MediaSession.ConnectionResult {
                        val result = super.onConnect(session, controller)
                        return androidx.media3.session.MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                            // 在默认 session 命令之上叠加自定义命令;playerCommands 保持 builder 默认全集
                            .setAvailableSessionCommands(
                                result.availableSessionCommands.buildUpon()
                                    .add(SessionCommand(COMMAND_TOGGLE_VIDEO, android.os.Bundle.EMPTY))
                                    .add(SessionCommand(COMMAND_RELOAD_CURRENT, android.os.Bundle.EMPTY))
                                    .build(),
                            )
                            .build()
                    }

                    override fun onCustomCommand(
                        session: MediaSession,
                        controller: MediaSession.ControllerInfo,
                        command: SessionCommand,
                        args: android.os.Bundle,
                    ): com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.SessionResult> {
                        if (command.customAction == COMMAND_TOGGLE_VIDEO) {
                            val isVideo = toggleVideoSource()
                            return com.google.common.util.concurrent.Futures.immediateFuture(
                                SessionResult(
                                    SessionResult.RESULT_SUCCESS,
                                    android.os.Bundle(1).apply { putBoolean(EXTRA_IS_VIDEO, isVideo) },
                                ),
                            )
                        }
                        if (command.customAction == COMMAND_RELOAD_CURRENT) {
                            // 音质设置变更后重新打开当前源(移除+插回换新 resolver,保留进度/MV 态)
                            val reloaded = reloadCurrentItem()
                            return com.google.common.util.concurrent.Futures.immediateFuture(
                                SessionResult(
                                    SessionResult.RESULT_SUCCESS,
                                    android.os.Bundle(1).apply { putBoolean(EXTRA_RELOADED, reloaded) },
                                ),
                            )
                        }
                        return super.onCustomCommand(session, controller, command, args)
                    }
                },
            )
            .build()

        player = exoPlayer
        mediaSession = session

        exoPlayer.addListener(persistenceListener)
        exoPlayer.addListener(crossfadeListener)
        exoPlayer.addListener(videoCleanupListener)
        exoPlayer.addListener(errorListener)
        registerNetworkRetry()
        observeCrossfadeSetting()
        // 先在主线程打开恢复闸门,避免读盘期间用户新建的队列被旧快照覆盖。
        restoring = true
        startPeriodicSave(exoPlayer)
        restoreJob = scope.launch { restore(exoPlayer) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player ?: return
        if (!p.playWhenReady || p.mediaItemCount == 0) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        periodicSaveJob?.cancel()
        restoreGuardJob?.cancel()
        restoreJob?.cancel()
        // saveSnapshot 本身只负责从主线程采样,真正写盘在 snapshotMutex 中串行完成。
        // 这里必须在取消 scope 前等待最后一次写入,否则服务销毁会把它自己的保存任务取消掉。
        // ⚠ 恢复闸门未关闭且队列为空 = 冷启动过渡态,此时保存会误清磁盘上的旧快照,跳过。
        player?.let { p ->
            if (!(restoring && p.mediaItemCount == 0)) {
                saveSnapshot(p, force = true, waitForWrite = true)
            }
        }
        player?.removeListener(persistenceListener)
        player?.removeListener(crossfadeListener)
        player?.removeListener(videoCleanupListener)
        player?.removeListener(errorListener)
        errorSkipJob?.cancel()
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        fadeJob?.cancel()
        mediaSession?.run {
            release()
            mediaSession = null
        }
        player?.release()
        player = null
        scope.cancel()
        fadeScope.cancel()
        super.onDestroy()
    }

    // ---------- 恢复 ----------

    private suspend fun restore(exoPlayer: ExoPlayer) {
        // 周期保存已在 onCreate 启动,这里只负责应用旧快照并保证恢复闸门一定关闭。
        var guardedByReady = false
        try {
            val snapshot = withContext(Dispatchers.IO) { store.load() }
            if (snapshot.isEmpty || destroyed || !kotlinx.coroutines.currentCoroutineContext().isActive) return
            withContext(Dispatchers.Main) {
                // 读盘期间用户可能已经点歌:有队列就别用旧快照覆盖用户操作。
                if (destroyed || exoPlayer.mediaItemCount > 0) return@withContext
                val items = snapshot.items.map { it.toMediaItem() }
                val startIndex = snapshot.startIndex.coerceIn(0, items.size - 1)
                // 恢复的当前曲若是 MV,登记为期望 MV 态,别被「非当前项清理/非预期 MV 回退」误清
                expectedVideoMediaId = items.getOrNull(startIndex)?.takeIf { isVideoItem(it) }?.mediaId
                exoPlayer.setMediaItems(items, startIndex, snapshot.positionMs)
                exoPlayer.shuffleModeEnabled = snapshot.shuffle
                exoPlayer.repeatMode = snapshot.repeatMode
                exoPlayer.prepare()
                // prepare 是异步的,不能在这里立刻解除 restoring。等 READY 后由守卫解除,
                // 过渡期的 timeline/position=0 事件全部丢弃,原快照才能保住。
                restoreGuardJob?.cancel()
                restoreGuardJob = fadeScope.launch {
                    kotlinx.coroutines.withTimeoutOrNull(10_000) {
                        kotlinx.coroutines.yield()
                        while (exoPlayer.playbackState != Player.STATE_READY && isActive) delay(50)
                    }
                    if (isActive && !destroyed) restoring = false
                }
                guardedByReady = true
            }
        } finally {
            // 空快照/用户已点歌/异常/取消路径:确保闸门一定解除;
            // 正常恢复路径由 restoreGuardJob 延后解除。
            if (!guardedByReady) restoring = false
        }
    }

    /**
     * 播放中定期落盘进度。稳定播放期间 ExoPlayer 不发任何事件,persistenceListener 不会触发,
     * 只靠事件保存的话最后一次落盘永远停在「刚开始播」那一刻(position≈0)——
     * 播放中被杀/闪退/强制退出后重开,进度回到开头(实测踩过)。暂停态由事件保存覆盖,这里只存播放态。
     */
    private fun startPeriodicSave(p: Player) {
        periodicSaveJob?.cancel()
        // 必须 Main:循环里读 p.isPlaying / currentPosition,ExoPlayer 只能在主线程访问(scope 是 IO,不能用)
        periodicSaveJob = fadeScope.launch {
            while (isActive) {
                delay(3_000)
                if (p.isPlaying) saveSnapshot(p)
            }
        }
    }

    private fun PlaybackPersistenceStore.PersistedItem.toMediaItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(bvid)
            // 已下载曲带 file://,直接离线还原;旧快照/在线曲回退 bili:// 现取
            .setUri(uri?.takeIf { it.isNotBlank() } ?: "bili://$bvid")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .apply { cover?.let { setArtworkUri(android.net.Uri.parse(it)) } }
                    .setExtras(
                        android.os.Bundle().apply {
                            if (durationSec > 0) putLong(dev.avsong.ui.META_DURATION_SEC, durationSec)
                            // 恢复现场按 uri 还原 MV 标记:biliMediaSourceFactory 依它合成音视频源,
                            // UI 依它画画面层;不还原会出现「service 在解视频、UI 以为是纯音频」
                            if (uri?.startsWith("${BiliDataSources.MV_SCHEME}:") == true) {
                                putBoolean(EXTRA_IS_VIDEO, true)
                            }
                        },
                    )
                    .build(),
            )
            .build()

    // ---------- 交叉淡入淡出 ----------
    //
    // 结构:monitor(协程)在曲末把音量渐弱到 0 → ExoPlayer 自动切下一首 →
    // onMediaItemTransition 记录「该淡入了」→ onPlayWhenReadyChanged 把音量渐强回来。
    // 三条状态只在主线程读写,没有并发问题。

    private val crossfadeListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val p = player ?: return
            if (!playWhenReady) {
                // 暂停/被打断:取消在跑的渐变并回满音量,再播时不做淡入
                fadeJob?.cancel()
                fadeInJob?.cancel()
                p.volume = 1f
                return
            }
            p.volume = 1f
            startCrossfadeMonitor()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val p = player ?: return
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                // 手动切歌/跳播:静默保住满音量(上一首可能刚被渐弱过)
                p.volume = 1f
                crossfadeFrom = null
                startCrossfadeMonitor()
                return
            }
            // 单曲循环时同一首回到开头,不算切歌(否则会越播越轻)
            if (mediaItem != null && mediaItem == crossfadeFrom) {
                p.volume = 1f
                crossfadeFrom = null
                startCrossfadeMonitor()
                return
            }
            // 只有「曲末确实渐弱过」才做渐强:否则(时长未知/用户中途起播/功能关闭)
            // 把音量置 0 会让新曲开头静音,像是坏了
            val fadeOutMs = SettingsStore.state.value.crossfadeMs
            if (fadeOutMs <= 0 || crossfadeFrom == null) {
                p.volume = 1f
                crossfadeFrom = null
                startCrossfadeMonitor()
                return
            }
            crossfadeFrom = null
            // 自动切歌:新曲从静音渐强上来(曲末渐弱已把音量压到 0)
            p.volume = 0f
            fadeInJob?.cancel()
            fadeInJob = fadeScope.launch {
                val steps = 25
                for (i in 1..steps) {
                    player?.volume = i / steps.toFloat()
                    delay((FADE_IN_MS / steps).coerceAtLeast(1))
                }
                player?.volume = 1f
            }
            startCrossfadeMonitor()
        }
    }

    private fun startCrossfadeMonitor() {
        fadeJob?.cancel()
        val p = player ?: return
        if (p.mediaItemCount == 0) return
        // 0=关闭:不仅要停渐弱,还要把可能已被压低的音量拉回来
        val fadeOutMs = SettingsStore.state.value.crossfadeMs.toLong()
        if (fadeOutMs <= 0) {
            if (p.volume < 1f) p.volume = 1f
            return
        }
        fadeJob = fadeScope.launch {
            while (isActive) {
                val pl = player ?: return@launch
                val dur = pl.duration
                if (pl.isPlaying && dur != C.TIME_UNSET && dur > 0) {
                    val remain = dur - pl.currentPosition
                    if (remain in 1..fadeOutMs) {
                        crossfadeFrom = pl.currentMediaItem
                        val ok = fadeOut(pl, remain)
                        if (ok) return@launch
                    }
                }
                delay(200)
            }
        }
    }

    /** 曲末渐弱:按剩余时长等比例把音量降到 0;被暂停/手动切歌打断时恢复音量并退出。 */
    private suspend fun fadeOut(player: ExoPlayer, remainMs: Long): Boolean {
        val startAt = SystemClock.elapsedRealtime()
        while (true) {
            val p = player
            val left = remainMs - (SystemClock.elapsedRealtime() - startAt)
            if (left <= 0) break
            if (!p.isPlaying || p.currentMediaItem != crossfadeFrom) {
                fadeScope.launch { p.volume = 1f }
                return true
            }
            p.volume = (left.toFloat() / remainMs).coerceIn(0f, 1f)
            delay(50)
        }
        // 队列到头没有下一首:别把音量留在 0,否则下一轮起播是哑的
        if (!player.hasNextMediaItem()) {
            player.volume = 1f
            crossfadeFrom = null
            return false
        }
        player.volume = 0f
        return true
    }

    // ---------- 错误自愈 ----------
    //
    // 队列里偶发坏稿(稿件删除/地区限制/取流失败)不该让整条播放停住:
    // 非网络原因 → 延迟 1.2s 自动跳下一首(给 UI 留出提示时间);
    // 网络断开 → 不跳,原地等网络恢复后重试当前曲,避免把整队跳空。

    private val errorListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            val item = p.currentMediaItem
            val uri = item?.localConfiguration?.uri
            val isLocal = uri?.scheme.equals("file", ignoreCase = true)
            val title = item?.mediaMetadata?.title?.toString().orEmpty().ifBlank { "当前曲目" }

            // 断网:网络恢复回调会 prepare 重试,这里只提示,不动队列
            if (!isLocal && !hasNetwork()) {
                PlaybackNotices.emit("网络未连接,恢复后自动继续")
                return
            }
            // MV 态播放失败(视频取流/解码失败):不能按普通坏稿跳下一首,
            // 原位切回纯音频继续当前曲(用户要求 MV 加载失败自动回退)。
            if (isVideoItem(item)) {
                errorSkipJob?.cancel()
                fadeScope.launch { fallbackVideoToAudio() }
                return
            }
            if (p.mediaItemCount <= 1 || !p.hasNextMediaItem()) {
                // 没有下一首可跳:保留 UI 的「重试」Snackbar 负责反馈,这里不重复提示
                return
            }
            if (consecutiveSkips >= MAX_CONSECUTIVE_SKIPS) {
                PlaybackNotices.emit("连续 $MAX_CONSECUTIVE_SKIPS 首播放失败,已停止")
                return
            }
            errorSkipJob?.cancel()
            errorSkipJob = fadeScope.launch {
                delay(AUTO_SKIP_DELAY_MS)
                val pl = player ?: return@launch
                // 等待期间用户已重试/切歌/暂停:不再自动跳
                if (pl.playerError == null || !pl.playWhenReady) return@launch
                if (pl.mediaItemCount <= 1 || !pl.hasNextMediaItem()) return@launch
                consecutiveSkips++
                PlaybackNotices.emit("「$title」播放失败,已自动跳过")
                skipToNextForError(pl)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // 真正播起来了才清零,避免「每首都在 prepare 阶段失败」被无限跳过
            if (playbackState == Player.STATE_READY) consecutiveSkips = 0
        }
    }

    /**
     * 跳到下一首并续播。REPEAT_MODE_ONE 下 seekToNextMediaItem 会回到当前项,
     * 临时切成 ALL 再还原(只影响这次跳转,不改变用户设置)。
     */
    private fun skipToNextForError(p: ExoPlayer) {
        val oldRepeat = p.repeatMode
        if (oldRepeat == Player.REPEAT_MODE_ONE) p.repeatMode = Player.REPEAT_MODE_ALL
        val shouldPlay = p.playWhenReady
        p.seekToNextMediaItem()
        if (oldRepeat == Player.REPEAT_MODE_ONE) p.repeatMode = Player.REPEAT_MODE_ONE
        if (shouldPlay) p.play()
    }

    private fun registerNetworkRetry() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                fadeScope.launch { retryIfNetworkErrorCleared() }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
    }

    /** 网络恢复:只有「当前仍处于错误态且本来要播」才重试,用户主动暂停的不打扰。 */
    private fun retryIfNetworkErrorCleared() {
        val p = player ?: return
        if (p.playerError == null || !p.playWhenReady) return
        p.prepare()
        p.play()
        PlaybackNotices.emit("网络已恢复,继续播放")
    }

    private fun hasNetwork(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 交叉淡入淡出设置变化:关闭时立刻停渐弱并回满音量;重新开启时重启监视。 */
    private fun observeCrossfadeSetting() {
        scope.launch {
            SettingsStore.state.map { it.crossfadeMs }.distinctUntilChanged().collect { ms ->
                withContext(Dispatchers.Main) {
                    if (ms <= 0) {
                        fadeJob?.cancel()
                        fadeInJob?.cancel()
                        player?.volume = 1f
                        crossfadeFrom = null
                    } else {
                        startCrossfadeMonitor()
                    }
                }
            }
        }
    }

    // ---------- 保存 ----------

    private val persistenceListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                )
            ) {
                saveSnapshot(player)
            }
        }
    }

    private fun saveSnapshot(
        p: Player,
        force: Boolean = false,
        waitForWrite: Boolean = false,
    ) {
        // 恢复现场期间(setMediaItems/prepare 会连发 TIMELINE/PLAYBACK_STATE 事件)不落盘:
        // 此时的进度/索引是过渡态,写回去会污染快照
        if (restoring && !force) return
        val now = android.os.SystemClock.elapsedRealtime()
        // 3s 节流;但暂停/切歌(非播放态变化)立即存
        val important = !p.isPlaying
        if (!force && !important && now - lastSaveElapsed < 3_000) return
        lastSaveElapsed = now

        // 采样即分配版本:异步写入真正执行时若发现已有更新版本排在后面,就丢弃自己,
        // 防止「旧快照的 IO 任务晚于新快照落盘」把进度写回开头。
        val version = ++latestSnapshotVersion
        val write: suspend () -> Unit
        if (p.mediaItemCount == 0) {
            write = {
                snapshotMutex.withLock {
                    if (version >= latestSnapshotVersion) store.clear()
                }
            }
        } else {
            val items = (0 until p.mediaItemCount).map { i ->
                val m = p.getMediaItemAt(i)
                val md = m.mediaMetadata
                PlaybackPersistenceStore.PersistedItem(
                    bvid = m.mediaId ?: return@map PlaybackPersistenceStore.PersistedItem("", "", "", null),
                    title = md.title?.toString().orEmpty(),
                    artist = md.artist?.toString().orEmpty(),
                    cover = md.artworkUri?.toString(),
                    // Media3 1.x:uri 挪进了 localConfiguration(裸 m.uri 不存在)
                    uri = m.localConfiguration?.uri?.toString(),
                    durationSec = md.extras?.getLong(dev.avsong.ui.META_DURATION_SEC, 0L) ?: 0L,
                )
            }.filter { it.bvid.isNotBlank() }

            val snapshot = PlaybackPersistenceStore.Snapshot(
                items = items,
                startIndex = p.currentMediaItemIndex.coerceIn(0, items.lastIndex.coerceAtLeast(0)),
                positionMs = p.currentPosition.coerceAtLeast(0),
                shuffle = p.shuffleModeEnabled,
                repeatMode = p.repeatMode,
                playWhenReady = p.playWhenReady,
            )
            write = {
                snapshotMutex.withLock {
                    if (version >= latestSnapshotVersion) store.save(snapshot)
                }
            }
        }
        if (waitForWrite) runBlocking(Dispatchers.IO) { write() } else scope.launch { write() }
    }

    // ---------- MV 画面切换(自定义 session command,service 侧执行) ----------
    //
    // controller 侧 MediaItem 不带 localConfiguration(binder 安全裁剪),拿不到 uri;
    // 只能在这里(service 端)对当前项做原位替换。返回切换后的 MV 态。

    /**
     * MV 画面开/关(逐曲):翻转当前曲 uri 在 bili:// 与 bili-mv:// 之间。
     * ⚠ 实现必须走「移除+原位插回+bvid 定位 seek」,不能 replaceMediaItem:
     * replace 在 shuffle 下会重排 shuffle order 甩飞当前项(实测 Father Figure→Call your name)。
     * remove 瞬间 ExoPlayer 自动前移播下一首(1~2s),插回后按 bvid 找回并 seek 回原进度续播。
     * 返回是否切到了 MV。
     */
    /**
     * MV 只作用于当前播放:切换/跳播到别的曲目时,把旧队列项恢复成纯音频项。
     * 否则 toggle 时原地改写的那条 MediaItem 会一直带 is_video=true / bili-mv://,
     * 切走再切回来又会自动变成 MV 画面(用户报的 bug)。
     * ⚠ 只改非当前项(当前项由 toggle/fallback 自己重建),避免影响正在播放的源。
     */
    // MV 操作(remove+add)期间自己的 transition 不触发清理/回退;显式开启的 MV 曲目 id
    @Volatile private var mutatingVideoItem = false
    private var expectedVideoMediaId: String? = null

    private val videoCleanupListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mutatingVideoItem) return
            val p = player ?: return
            val keepId = mediaItem?.mediaId
            val expected = expectedVideoMediaId
            if (keepId != expected) expectedVideoMediaId = null
            clearStaleVideoItems(keepMediaId = keepId)
            // 兜底:切进一首当前项仍带 is_video 但并未显式开启 MV 的歌(可能来自缓存 MediaSource),
            // 原位重建为纯音频(否则「切走再切回还是 MV」在播放态偶发复现)。
            if (keepId != null && keepId != expected && isVideoItem(p.currentMediaItem)) {
                fadeScope.launch { fallbackVideoToAudio(notice = null) }
            }
        }
    }

    private fun clearStaleVideoItems(keepMediaId: String?) {
        val p = player ?: return
        for (i in 0 until p.mediaItemCount) {
            val item = p.getMediaItemAt(i)
            if (!isVideoItem(item)) continue
            if (item.mediaId == keepMediaId) continue
            val bvid = item.localConfiguration?.uri?.host ?: item.mediaId ?: continue
            val audioItem = item.buildUpon()
                .setUri("bili://$bvid")
                .setMediaMetadata(
                    item.mediaMetadata.buildUpon().setExtras(
                        android.os.Bundle().apply {
                            putBoolean(EXTRA_IS_VIDEO, false)
                            item.mediaMetadata.extras?.getLong(dev.avsong.ui.META_DURATION_SEC, 0L)
                                ?.takeIf { it > 0 }
                                ?.let { putLong(dev.avsong.ui.META_DURATION_SEC, it) }
                        },
                    ).build(),
                )
                .build()
            p.replaceMediaItem(i, audioItem)
        }
    }

    /** MV 事实源是 metadata.extras 的 is_video 标记,**不是 uri**(见 toggleVideoSource 注释);
     * scheme 只作旧 item 的兜底。 */
    private fun isVideoItem(item: MediaItem?): Boolean {
        val cur = item ?: return false
        return cur.mediaMetadata.extras?.getBoolean(EXTRA_IS_VIDEO) == true ||
            BiliDataSources.MV_SCHEME.equals(cur.localConfiguration?.uri?.scheme ?: "", ignoreCase = true)
    }

    private fun toggleVideoSource(): Boolean {
        val p = player ?: return false
        val cur = p.currentMediaItem ?: return false
        val curUri = cur.localConfiguration?.uri ?: return false
        val bvid = curUri.host ?: return false
        // ⚠ MV 事实源是 metadata.extras 的 is_video 标记,**不是 uri**:
        // biliMediaSourceFactory 对 MV 曲返回 MergingMediaSource,其 getMediaItem() 是第一个
        // 子源(音频轨)的 item —— 播放列表里的 uri 恒为 bili://(实测);只按 scheme 判断会
        // 永远 toVideo=true,表现为「只能开、关不掉」。scheme 只作旧 item 的兜底。
        val toVideo = !isVideoItem(cur)
        val resumeMs = p.currentPosition.coerceAtLeast(0)
        // 用 playWhenReady 而非 isPlaying:MV 缓冲/加载中 isPlaying=false,但用户意图仍是播放
        val wasPlaying = p.playWhenReady

        // MV 态写进 extras:MediaMetadata 跨 binder 可读,controller 侧可据此画勾选态
        val newItem = cur.buildUpon()
            .setUri(if (toVideo) "${BiliDataSources.MV_SCHEME}://$bvid" else "bili://$bvid")
            .setMediaMetadata(
                cur.mediaMetadata.buildUpon().setExtras(
                    android.os.Bundle().apply {
                        putBoolean(EXTRA_IS_VIDEO, toVideo)
                        cur.mediaMetadata.extras?.getLong(dev.avsong.ui.META_DURATION_SEC, 0L)
                            ?.takeIf { it > 0 }
                            ?.let { putLong(dev.avsong.ui.META_DURATION_SEC, it) }
                    },
                ).build(),
            )
            .build()

        val oldIndex = p.currentMediaItemIndex
        expectedVideoMediaId = if (toVideo) bvid else null
        mutatingVideoItem = true
        try {
            // 暂停再动:避免 remove 瞬间真的把下一首播起来(闪播)
            p.pause()
            p.removeMediaItem(oldIndex)
            p.addMediaItem(oldIndex, newItem)
            // 按 mediaId(bvid)找回新位置:shuffle order 变化后 index 不可信
            val newIndex = (0 until p.mediaItemCount).firstOrNull { p.getMediaItemAt(it).mediaId == bvid } ?: -1
            if (newIndex >= 0) {
                p.seekTo(newIndex, resumeMs)
            }
            if (wasPlaying) p.play()
        } finally {
            mutatingVideoItem = false
        }
        return toVideo
    }

    /**
     * MV 播放失败回退:把当前项原位换回 `bili://`(纯音频),保留进度与播放意图。
     * 不跳下一首(普通错误自愈走 errorListener 的自动跳过,MV 错误在进入该分支前拦截)。
     */
    private fun fallbackVideoToAudio(notice: String? = "MV 加载失败,已切回音频") {
        val p = player ?: return
        if (mutatingVideoItem) return
        val cur = p.currentMediaItem ?: return
        if (!isVideoItem(cur)) return
        val bvid = cur.localConfiguration?.uri?.host ?: cur.mediaId ?: return
        val resumeMs = p.currentPosition.coerceAtLeast(0)
        val shouldPlay = p.playWhenReady

        val newItem = cur.buildUpon()
            .setUri("bili://$bvid")
            .setMediaMetadata(
                cur.mediaMetadata.buildUpon().setExtras(
                    android.os.Bundle().apply {
                        putBoolean(EXTRA_IS_VIDEO, false)
                        cur.mediaMetadata.extras?.getLong(dev.avsong.ui.META_DURATION_SEC, 0L)
                            ?.takeIf { it > 0 }
                            ?.let { putLong(dev.avsong.ui.META_DURATION_SEC, it) }
                    },
                ).build(),
            )
            .build()

        val oldIndex = p.currentMediaItemIndex
        expectedVideoMediaId = null
        mutatingVideoItem = true
        try {
            p.pause()
            p.removeMediaItem(oldIndex)
            p.addMediaItem(oldIndex, newItem)
            val newIndex = (0 until p.mediaItemCount).firstOrNull { p.getMediaItemAt(it).mediaId == bvid } ?: -1
            if (newIndex >= 0) p.seekTo(newIndex, resumeMs)
            p.prepare()
            if (shouldPlay) p.play()
        } finally {
            mutatingVideoItem = false
        }
        notice?.let { PlaybackNotices.emit(it) }
    }

    /**
     * 音质设置变更后重载当前曲:同样的「移除+原位插回」,让新的 resolver 按新音质重新取链。
     * exoPlayer 已缓存的 media source 不会因为设置变化重新请求,只能换一个源实例。
     * 离线 file:// 曲不需要重载(本地文件没有音质可选),返回 false。
     */
    private fun reloadCurrentItem(): Boolean {
        val p = player ?: return false
        val cur = p.currentMediaItem ?: return false
        val curUri = cur.localConfiguration?.uri ?: return false
        val scheme = curUri.scheme?.lowercase()
        if (scheme != "bili" && scheme != BiliDataSources.MV_SCHEME) return false
        val bvid = curUri.host ?: cur.mediaId ?: return false
        // MV 态按 metadata 标记判断(见 toggleVideoSource 注释;uri 恒为 bili://)
        val isVideo = cur.mediaMetadata.extras?.getBoolean(EXTRA_IS_VIDEO) == true ||
            BiliDataSources.MV_SCHEME.equals(curUri.scheme ?: "", ignoreCase = true)
        val resumeMs = p.currentPosition.coerceAtLeast(0)
        val wasPlaying = p.isPlaying

        val newItem = cur.buildUpon()
            .setUri(if (isVideo) "${BiliDataSources.MV_SCHEME}://$bvid" else "bili://$bvid")
            .build()

        val oldIndex = p.currentMediaItemIndex
        p.pause()
        p.removeMediaItem(oldIndex)
        p.addMediaItem(oldIndex, newItem)
        val newIndex = (0 until p.mediaItemCount).firstOrNull { p.getMediaItemAt(it).mediaId == bvid } ?: -1
        if (newIndex >= 0) p.seekTo(newIndex, resumeMs)
        if (wasPlaying) p.play()
        return true
    }

    companion object {
        /** 自动切歌后新曲的渐强时长(淡出时长由设置 crossfadeMs 决定)。 */
        private const val FADE_IN_MS = 2_500L
        /** 播放错误后延迟多久自动跳下一首(留出提示条展示时间)。 */
        private const val AUTO_SKIP_DELAY_MS = 1_200L
        /** 连续跳过上限:防止队列里整批坏稿被一口气跳空。 */
        private const val MAX_CONSECUTIVE_SKIPS = 3
        /** 自定义命令:MV 画面开/关(controller 发起,service 执行 replaceMediaItem)。 */
        const val COMMAND_TOGGLE_VIDEO = "avsong.TOGGLE_VIDEO"
        /** 自定义命令:重新取流当前曲(音质设置变更后调用)。 */
        const val COMMAND_RELOAD_CURRENT = "avsong.RELOAD_CURRENT"
        /** toggle 结果 bundle key:切换后当前曲是否 MV 态。 */
        const val EXTRA_IS_VIDEO = "is_video"
        /** reload 结果 bundle key:是否真的重载了(离线/无当前曲时为 false)。 */
        const val EXTRA_RELOADED = "reloaded"
    }
}

/**
 * AvSong 媒体源工厂:按 uri scheme 产三种源 ——
 * - `bili://<bvid>` 纯音频(默认,离线曲走 file:// 也由 DefaultDataSource 分发)
 * - `bili-mv://<bvid>` 音频+视频合并(MV 画面播放;视频流经同一 resolver 现取)
 * - 其它(file:// 直链快照等)原样 ProgressiveMediaSource。
 * MV 用 MergingMediaSource(音轨来自 playurl audio 最高档,画面来自 video 档)保持
 * 时间轴一致,单 ExoPlayer 实例渲染,无需音画同步逻辑。
 */
private fun biliMediaSourceFactory(context: android.content.Context): androidx.media3.exoplayer.source.MediaSource.Factory {
    val resolverFactory = BiliDataSources.create(context)
    val progressive = ProgressiveMediaSource.Factory(resolverFactory)
    return object : androidx.media3.exoplayer.source.MediaSource.Factory {
        override fun setDrmSessionManagerProvider(
            provider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider,
        ): androidx.media3.exoplayer.source.MediaSource.Factory = this

        override fun setLoadErrorHandlingPolicy(
            policy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy,
        ): androidx.media3.exoplayer.source.MediaSource.Factory = this

        override fun getSupportedTypes(): IntArray = intArrayOf(C.CONTENT_TYPE_OTHER)

        override fun createMediaSource(mediaItem: MediaItem): androidx.media3.exoplayer.source.MediaSource {
            val uri = mediaItem.localConfiguration?.uri ?: return progressive.createMediaSource(mediaItem)
            val bvid = uri.host ?: mediaItem.mediaId
            // MV 条件:显式 bili-mv://(toggle 时改写的当前曲);file://(离线曲)不合成
            val mvScheme = BiliDataSources.MV_SCHEME.equals(uri.scheme ?: "", ignoreCase = true)
            if (mvScheme) {
                // 音频流沿用默认音质选路;视频流单独走 bili-mv://(resolver 内区分取链)
                val audio = progressive.createMediaSource(
                    mediaItem.buildUpon().setUri("bili://$bvid").build(),
                )
                val video = progressive.createMediaSource(
                    mediaItem.buildUpon().setUri("bili-mv://$bvid").build(),
                )
                return androidx.media3.exoplayer.source.MergingMediaSource(audio, video)
            }
            return progressive.createMediaSource(mediaItem)
        }
    }
}
