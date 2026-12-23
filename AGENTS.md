# AvSong — B 站音乐播放器(Android)

基于 B 站公开 API 的安卓音乐播放器:Kotlin + Jetpack Compose + Material 3 + Media3(ExoPlayer)。纯客户端、匿名使用、无后端。

## 文档导航(先看这个)

- [docs/SPEC.md](docs/SPEC.md) — 现行功能与交互规范(界面/交互/数据口径,做 UI/行为改动前必读)
- [docs/PITFALLS.md](docs/PITFALLS.md) — 实测硬坑与工程红线(改代码前必读,编号稳定可引用)
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — 模块地图、数据流、播放链路、线程模型、版本矩阵
- [docs/bilibili-api.md](docs/bilibili-api.md) — B 站端点配方 + 实测记录(改数据层前必读)
- [docs/bilibili-api-catalog.md](docs/bilibili-api-catalog.md) — 接口普查:可用/不可用候选 + 功能映射
- [docs/ROADMAP.md](docs/ROADMAP.md) — 未完成任务 / 技术债 / 长期想法
- [docs/CHANGELOG.md](docs/CHANGELOG.md) — 已完成历史归档

**文档维护约定**:AGENTS.md 只做入口、操作手册与红线摘要,不放长文、规范或历史。新知识超过三行必须落到对应 docs(功能规范→SPEC,工程陷阱→PITFALLS,架构/版本→ARCHITECTURE,API 配方→bilibili-api,任务进展→ROADMAP/CHANGELOG),本文只留一行指针;只写现行规则,不写演变史(历史在 git log)。

## 快速命令

```bash
./gradlew.bat assembleDebug          # 构建 APK → app/build/outputs/apk/debug/app-debug.apk
./gradlew.bat installDebug           # 构建并安装到当前唯一设备
./gradlew.bat testDebugUnitTest      # JVM 单测(纯逻辑:选流/LRC/格式化/直达解析/WBI)
./gradlew.bat assembleRelease        # R8 release(debug 签名)→ app/build/outputs/apk/release
```

- 多设备时先 `adb devices`,用 `-s <serial>` 或设置 `ANDROID_SERIAL` 指定目标。
- 本机 Android SDK:`D:\sdk`(platform-tools、build-tools 35/36、platforms 34/35/36)。
- JDK 21(Temurin)已装,Gradle 8.14.3(wrapper 自带)。

### 测试设备

| 设备 | adb 地址 | 系统 |
|---|---|---|
| MuMu 12 模拟器 | `192.168.31.41:5555`(`adb connect` 后可用) | Android 12 / API 32 / x86_64 |
| AVD Medium_Phone | `emulator-5554` | Android 16 / API 36 |

- MuMu 端口可用 `"D:\MuMuPlayer\nx_main\MuMuManager.exe" info -v all` 查询(输出 JSON 里的 `adb_port`/`adb_host_ip`)。
- UI 自动化:`adb shell input tap/swipe/text`;状态验证:`adb shell dumpsys media_session | grep -m1 state=PlaybackState`(state=3 即 PLAYING)。
- 中文输入用 `adb shell input text` 传 URL 编码会失败,**改用英文关键词测试搜索**(如 `linkin`)。

### 测试机坑(实测踩过)

- **MuMu 上 `svc wifi disable` 会连带断掉 adb 通道**(设备 offline)。恢复:`"D:\MuMuPlayer\nx_main\MuMuManager.exe" sh -v 0 -c "svc wifi enable"`(宿主直连,不依赖 adb)。
- **封面旋转/弹幕动画让 uiautomator 拿不到 idle**,且静默留下旧 ui.xml(读起来像「部署回退了」)。先 `rm /sdcard/ui.xml` 再 dump 并确认成功输出,或先发 KEYCODE_MEDIA_PAUSE(127)停掉动画。
- MuMu 是 **360dp 窄屏(wm density 640 = 1dp=4px)**,adb 手势坐标按 4x 换算;`screencap` 滞后输入一帧,像素级验证用连拍。
- 并发会话(BiliTune)同机抢前台时,`dumpsys media_session` 要**按包名过滤**段落,否则抓到别人的会话。
- 长视频(如 65h 课程)的「下载」不要拿来当测试项,流式下不完。

## 核心红线(完整清单与实测来由见 docs/PITFALLS.md)

- B 站 API 规则以 [docs/bilibili-api.md](docs/bilibili-api.md) 为准;HTTP 出口复用 `BiliHttp`/`BiliHttpDataSourceFactory`(UA/Referer/buvid/登录 Cookie 已处理)。直链 ~3h 过期,绝不缓存 audioUrl,播放永远走 `bili://`。
- `playurl` 用 `fnval=4048`;可空 DTO 字段必须声明可空并 `.orEmpty()`(`dolby.audio`、收藏夹 `medias` 等),否则 explicitNulls 解析崩溃。搜索标题必须过 `stripEmTags()`。
- 主线程禁同步连 Media3 服务(ANR),控制走 `withController {}`;ExoPlayer 操作切主线程;`MediaController.sendCustomCommand` 主线程调用、`.get()` 切 IO。
- 队列重排用 `moveMediaItem`,别手动 `seekTo`;开 shuffle 必须把 `repeatMode` 从 ONE 拉回 ALL。
- 自定义 session 命令要在 `AvailableSessionCommands` 与 `onCustomCommand` 两处注册;MV 态以 `MediaMetadata.extras.is_video` 为事实源(不看 uri);切音质走 `RELOAD_CURRENT`(remove+add 当前项)。
- 离线曲:`BiliDataSources` 下游必须包 `DefaultDataSource.Factory`;`PersistedItem` 必须存 `uri`;下载曲封面统一走 `DownloadedStore.coverFor(track)`。
- 冷启动恢复现场 = 暂停态、不自动续播;恢复期间不能调 `pause()`(会覆盖快照进度);稳定播放靠 3s 周期落盘(`startPeriodicSave`)。
- 版本矩阵以 `gradle/libs.versions.toml` + wrapper 为准;升级 Compose BOM ≥ 2026.08 需要 AGP 9.1+(破坏性),动版本前先读 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。
- 应用内自更新按版本号认包(PITFALLS #29);下载状态完成后复位 `idle`。

## 代码约定

- 无 DI 框架:Application 持单例,ViewModel 经 `ViewModelProvider.Factory` 注入;新增仓库实现改 `AvSongApp` 一处即可。
- 序列化统一 kotlinx.serialization + `ignoreUnknownKeys`(B 站响应字段多且常变)。
- UI 状态:`StateFlow<MainUiState>` 单状态树;播放器状态经 `PlayerController.playerState()` 流合并。
- 注释解释"为什么"(尤其是实测踩坑结论),不复述代码。
- **改共享调用点(如 AvSongApp 的 composable 接线)先 grep 现有参数**:签名常带默认空实现,编译不报错但表现为「点了没反应」;并行会话可能同时改同一文件,构建失败先看错误文件是不是自己改的,改完 grep 关键 UI 文本确认区块没被覆盖丢失。
- **提交/推送/发版只在用户明确说的时候做**(功能没修完时别急着 push/release)。默认节奏 = 改代码 + `assembleDebug` 装机验证,改完汇报,等指令。
- 改功能前先查 [docs/SPEC.md](docs/SPEC.md) 对应规范与 [docs/PITFALLS.md](docs/PITFALLS.md) 红线;改完同步更新相关文档(长内容进 docs,不在 AGENTS 堆叠)。
