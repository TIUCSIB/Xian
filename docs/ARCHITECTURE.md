# 架构与设计决策

## 模块地图与数据流

```
app/src/main/java/dev/avsong/
├── AvSongApp.kt            # Application:PlayerController 实例 + 各仓库单例
├── MainActivity.kt         # 单 Activity,请求通知权限,edge-to-edge
├── domain/                 # Song 模型、SongRepository 接口、分页
├── data/
│   ├── BiliConstants.kt    # UA / Referer / host 常量
│   ├── BiliHttp.kt         # OkHttp 单例:自动注入 UA/Referer/buvid+登录 Cookie
│   ├── BiliSongRepository.kt  # ★ 核心数据源(object 单例):搜索/榜单/联想/取流/直达
│   ├── CollectionRepository.kt # UP 合集解析/翻页/追合集合并
│   ├── FavoriteRepository.kt  # 收藏夹=歌单(读/写,写带 csrf=bili_jct;aid/check 双缓存)
│   ├── ReplyRepository.kt  # 热评(播放页弹幕数据源)
│   ├── LocalPlaylistStore.kt # 本地自建歌单(DataStore JSON,纯本地不走 B 站)
│   ├── PlayHistoryStore.kt # 本地播放历史(DataStore)
│   ├── SearchHistoryStore.kt # 本地搜索历史(DataStore,去重/上限20)
│   ├── DownloadedStore.kt  # ★ 已下载元数据(DataStore JSON,自愈剪枝+孤儿扫描)
│   ├── DownloadManager.kt  # 下载落盘(bvid 前缀文件名,流式写)
│   ├── FakeSongRepository.kt  # 直链测试音频(回退验证 UI 链路)
│   ├── auth/               # AuthStore / QrLogin / CookieRefresh(§15)
│   ├── lyric/LyricRepository.kt # ★ 歌词多源:网易云→QQ音乐→lrclib→B站字幕 + bgm 增强
│   └── remote/             # DTO(BiliDtos 含 flac/dolby)+ WbiSign(备用)
├── player/
│   ├── MusicService.kt     # MediaSessionService + 现场持久化 + 交叉淡入淡出 + MV 合成源/自定义命令
│   ├── PlayerController.kt # UI↔服务桥:withController {} + PlayerState 流 + 队列操作
│   ├── PlaybackPersistenceStore.kt # 队列/进度/模式快照(⚠ PersistedItem 带 uri)
│   ├── BiliDataSources.kt  # ★ bili:// 与 bili-mv:// → ResolvingDataSource:现取直链+CDN换源+file://分发
│   └── BiliHttpDataSourceFactory.kt  # 带 Referer 的 DefaultHttpDataSource
└── ui/
    ├── AvSongApp.kt        # Scaffold + NavHost + 迷你条/底栏熔接 + 播放面板 + 各弹窗接线
    ├── AppBottomBar.kt     # 底部导航:首页/搜索/歌单/我的(悬浮圆角胶囊,无涟漪)
    ├── MainViewModel.kt    # 全局 UI 状态 + 播放控制 + 下载/队列提示流
    ├── ViewModelFactory.kt # remember*ViewModel 系列(Application 依赖注入)
    ├── MiniPlayerBar.kt    # 迷你条(与底栏熔接;播放键环形进度;封面旋转)
    ├── common/             # ★ 共享组件:SongList/SongRow/CoverArt/SkeletonList/ThemedNotice/RefreshIndicator
    ├── theme/              # Theme.kt(双主题 seed 派生)/ ThemeStore / Type.kt(Noto Sans SC)
    ├── home/  search/  login/
    ├── library/            # 歌单中心 + 收藏夹/合集/本地歌单详情(共用 PlaylistDetailContent)+ 收藏弹窗
    ├── history/PlayHistoryScreen.kt # 播放历史独立页
    ├── downloads/          # 已下载离线曲库
    ├── settings/           # PlaybackSettingsScreen / SettingsStore / AboutScreen
    ├── queue/QueueScreen.kt # QueueContent(仅队列抽屉用,无独立队列页)
    └── player/             # 播放页面板 + LyricView + ReplyDanmaku(热评弹幕)
```

数据流:`UI → MainViewModel → PlayerController → MediaController ↔ MusicService(ExoPlayer)`;
播放 URI 是 `bili://<bvid>`,ExoPlayer 打开时回调 `BiliDataSources` resolver → `BiliSongRepository.audioUrlsBlocking()` → view 补 cid → playurl(fnval=4048)取最高音质直链(FLAC>杜比>192K),错误重试时轮换 backupUrl。

## 技术选型(2026-10 定)

| 层 | 选择 | 理由 |
|---|---|---|
| 语言/UI | Kotlin + Jetpack Compose + Material 3 | 官方全家桶;Material You 动态取色 |
| 播放 | Media3(ExoPlayer + MediaSessionService) | 后台播放/通知栏/锁屏/蓝牙/音频焦点全托管,音乐 App 的命门 |
| 网络 | OkHttp + kotlinx.serialization(手写仓库,无 Retrofit) | B 站接口动态 query 多、需逐端点换 Referer,手写更直接;依赖已在 catalog 中备用 |
| DI | 无框架(Application 单例 + ViewModelFactory) | 项目规模不需要 Hilt;`BiliSongRepository` 是 object 单例 |
| 图片 | Coil 3(coil-compose + coil-network-okhttp) | 封面加载;hdslb.com 图片实测无需 Referer 即可显示 |

## 版本矩阵(勿随意动)

```
AGP 8.13.2 / Gradle 8.14.3(wrapper)/ Kotlin 2.2.21
Compose BOM 2026.06.01(=Compose 1.11.4)/ Material3 / Media3 1.11.1
minSdk 26 / target+compile 36 / JDK 17 目标(构建用 JDK 21)
```

- ⚠ **Compose BOM ≥ 2026.08 要求 AGP ≥ 9.1**(实测报 `Dependency 'androidx.compose.ui:ui-android:1.12.1' requires Android Gradle plugin 9.1.0`)。要升 BOM 必须连 AGP 9 + Gradle 9.6 一起升,且 AGP 9 有 built-in Kotlin 等破坏性变更。
- 项目路径含中文:AGP 默认拒绝构建,靠 `gradle.properties` 里 `android.overridePathCheck=true` 放行。目前构建/资源/签名均正常;若未来出现诡异的编码问题,第一嫌疑是路径,先挪到纯英文目录再排查别的。

## 播放链路时序(核心设计)

```
用户点歌
  └─ MainViewModel.playQueue(songs, index)
      └─ Song.toMediaItem(): uri = "bili://<bvid>"(fake 歌自带 https 直链则原样)
          └─ PlayerController.playQueue() → MediaController.setMediaItems/prepare/play
              └─ MusicService 内 ExoPlayer 开始加载
                  └─ ProgressiveMediaSource → ResolvingDataSource(BiliDataSources)
                      ├─ resolveDataSpec: bili:// → BiliSongRepository.audioUrlBlocking(bvid)
                      │     ├─ (缺 buvid 则 spi 先取)
                      │     ├─ view?bvid= → 真实 cid(⚠ 不信榜单 cid)
                      │     └─ playurl?fnval=16 → dash.audio 按 bandwidth 取最高 → baseUrl
                      └─ 换成 https 直链后交给 DefaultHttpDataSource(带 Referer+UA)拉流
```

**为什么用 bili:// 自定义 scheme 而不是入队前预取直链:**
1. B 站直链 ~3h 过期,预取的队列过夜必 403;resolver 在每次打开数据源时现取,天然自愈。
2. 整队 30 首预取 = 30×2 次 HTTP 串行等待(旧实现,实测点歌后要等数秒);现在点歌只解析当前首,秒开。
3. ExoPlayer 加载失败自动重试 → 再次回调 resolver → 中途过期也能救回。

## 状态管理

- 单一 `StateFlow<MainUiState>`(query/search/ranking/player 四分区),`PlayerController.playerState()` 的 callbackFlow 合并进来。
- 播放器事件(Media3 `Player.Listener.onEvents`)推全量快照,UI 无脑渲染。
- 进度条:PlayerScreen 本地 ticker(500ms 采样 `controller.currentPosition`),避免每秒全树重组;`LaunchedEffect` 以 `currentMediaId + isPlaying` 为 key。

## PlayerController 线程模型(ANR 教训)

- `MediaController.Builder.buildAsync().get()` **绝不能在 main 调**(首次绑定服务要等 MusicService 冷启动,主线程 `.get()` 直接 ANR,实测踩过)。
- 规则:已连接 → 同步执行;未连接 → 投递到内部 `scope(Dispatchers.Main.immediate)` 异步绑定后执行。UI 点击不等待。
- `playerState()` 流在 ViewModel 的 viewModelScope 里 collect,首帧会自动触发连接。

## 前台服务

- `MusicService : MediaSessionService`,manifest `foregroundServiceType="mediaPlayback"` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` 权限;通知完全由 Media3 生成(MEDIA_CONTROL 渠道),不要手写 MediaStyle 通知。
- `onTaskRemoved`:非播放态且队列为空才 `stopSelf()`。
- Android 13+ 通知权限在 MainActivity 启动时请求;拒绝不影响播放,只影响通知可见。

## 已知边界

- 匿名/普通登录 192K 封顶;大会员可选 FLAC/杜比(默认 LOSSLESS,无无损源自动降级);大会员取流优先 wbi 签名端点。
- 搜索只覆盖视频源(MV/现场/投稿);音乐区歌曲(sid)匿名无搜索接口。
- 多 P 视频一律取第一 P。
- 下载队列状态在内存:进程被杀后排队任务消失(已完成文件在);无后台下载服务。
- 不含手机本地音频文件(「本地曲库」未立项)。
- `MusicService` 补**错误自愈**:非网络错误自动跳下一首(连续 3 首停),断网原地等网络恢复;UI 关着也生效(service 侧)。
