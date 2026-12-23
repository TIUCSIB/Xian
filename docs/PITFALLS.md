# 实测陷阱与硬约束

> 改代码前先扫这里,每条都来自真机/实测踩坑。B 站接口相关配方见 [bilibili-api.md](bilibili-api.md)。
> 编号是稳定引用(`PITFALLS #N`),不要重排。

1. **B 站 API 一切规则见 [docs/bilibili-api.md](docs/bilibili-api.md)** —— 端点、参数、Header、响应路径、实测坑(榜单 cid 陷阱、-412、Referer)。
2. **直链 ~3h 过期**:绝不缓存 audioUrl;播放永远走 `bili://`。新页面加"播放"按钮时,直接 `song.toMediaItem()`,不要自己先取链。
3. **Referer 是硬要求**:`api.bilibili.com` 接口缺 Referer → 412;`*.bilivideo.com` 直链缺 Referer → 403。`BiliHttp` 和 `BiliHttpDataSourceFactory` 已处理,新 HTTP 出口务必复用。
4. **主线程禁止同步连 Media3 服务**:`PlayerController.ensureConnected` 若在主线程 `.get()` 会 ANR(踩过)。控制指令一律走 `withController {}`。
5. **路径含中文**:项目目录 `F:\自己写的项目\AvSong` 触发 AGP 检查,已用 `android.overridePathCheck=true` 绕过;若出现诡异的资源编码问题,先考虑挪到纯英文路径。
6. **版本矩阵锁死**:版本以 `gradle/libs.versions.toml` + wrapper 为准,矩阵与实测来由见 docs/ARCHITECTURE.md。⚠ 升级 Compose BOM 到 2026.08+ 会要求 AGP 9.1+(破坏性),动版本前先读它。
7. **搜索结果无 `<em>` 标签剥离会显示乱码**:标题必须过 `stripEmTags()`(已在仓库层做)。
8. **榜单条目自带 cid 但不可信**:必须经 view 重取(见 docs/bilibili-api.md 陷阱节)。
9. **登录端点域名是 `passport.bilibili.com`**,不是 api 域(用 api 域 generate 返回 404,实测踩过);成功时 Cookie 在 Set-Cookie 响应头,不在 body。配方见 docs/bilibili-api.md §9。
10. **playurl 用 fnval=4048**(不是 16)才带出 flac/dolby;⚠ `dash.dolby.audio` 实测常为 JSON `null`,DTO 必须声明 `List<AudioStream>?`(可空),否则 kotlinx explicitNulls 解析整个响应抛异常→Source error(踩过,崩溃)。
11. **ExoPlayer 只能在主线程操作**:`MusicService.restore()` 若在 IO 协程里直接 `setMediaItems` 会崩(`Player is accessed on the wrong thread`)。读盘走 IO,操作播放器用 `withContext(Dispatchers.Main)`。
12. **收藏操作要 aid 不是 bvid**:搜索结果/榜单/收藏夹内容尽量带 `Song.aid`,缺失时经 `FavoriteRepository.fetchAid()`(view 接口)补;写接口必须带 `csrf=bili_jct`。
13. **队列重排用 `moveMediaItem`,别手动 seekTo**:Media3 的 `moveMediaItem` 会自动保持"当前播放项"不变;若再手动 `seekTo(新索引)` 反而会跳歌(实测踩过)。见 `PlayerController.moveItem`。
14. **收藏夹清空后 `resource/list` 回 `medias:null`**(不是 `[]`):DTO 声明可空 + `.orEmpty()`,否则 kotlinx explicitNulls 抛异常(和陷阱 10 的 dolby null 同根因)。
15. **离线曲播放三处联动坑**:① `BiliDataSources` 的 resolver 下游必须包 `DefaultDataSource.Factory(context, http)` 按 scheme 分发(裸 `DefaultHttpDataSource` 只认 http);② Media3 1.x 取 uri 用 `MediaItem.localConfiguration?.uri`(裸 `m.uri` 编译不过);③ 现场快照 `PersistedItem` 必须存 `uri`,否则重启后离线曲被还原成 bili:// 断网即挂。下载曲的 `Song` 保持 `bvid/mediaId=真实bvid`、只把 `audioUrl` 填 `file://…`。
16. **Cookie 续期三个实测坑**(前两个都表现为 correspond 404,极易误判):① `correspondPath` 必须用 `cookie/info` 返回的 **timestamp** 做 RSA,**本地时间戳一律 404**;② JDK 的 `OAEPWithSHA-256AndMGF1Padding` 默认 MGF1 是 SHA-1,必须显式 `MGF1ParameterSpec.SHA256`,否则密文错 → 404;③ correspond 响应是 gzip。另:`ac_time_value` 在轮询响应的 **`data.refresh_token` 平级字段**(不在 `data.url` 里,照 BiliTune 只解析 url 会拿到 null)。配方见 docs/bilibili-api.md §15。
17. **MediaController 侧拿不到 MediaItem.uri**:`currentMediaItem.localConfiguration` 跨 binder 是 null(uri 是 session 私有数据)。要在 controller 侧判断/改当前曲 uri(如 MV 开关)必须走**自定义 session command**(service 端执行 replaceMediaItem);`ConnectionResult` 若手写 accept() 忘带 `DEFAULT_PLAYER_COMMANDS` 会把 session actions 压到只剩 128(迷你条消失、播放键失灵,实测)——用 `AcceptedResultBuilder(session)` 叠加 session 命令最稳。
18. **`MediaController.sendCustomCommand` 必须主线程调**(controller 绑定创建线程,IO 调用直接 IllegalStateException「wrong thread」);返回的 ListenableFuture.get() 是阻塞操作,要切 `Dispatchers.IO` 等。
19. **本机 Gradle 拉 Google Maven 超时**:dl.google.com 直连 Read timed out,但 git 代理(`127.0.0.1:10809`)可用——编译命令加 `-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=10809`(别写进 gradle.properties,代理不一定常开)。
20. **MergingMediaSource(音视频合并)两路数据源几乎同时打开**:resolver 的错误重试计数若按 bvid 单值记,第二路会被误判成「错误重试」直接落到备用 CDN——`BiliDataSources` 的计数 key 必须带音/视频 lane。
21. **MV 态不能用 item uri 判断**:`biliMediaSourceFactory` 对 MV 曲返回 `MergingMediaSource`,其 `getMediaItem()` 取第一个子源(音频轨)的 item —— 播放列表里 MV 曲的 uri 恒为 `bili://`(实测)。事实源只能是 `MediaMetadata.extras` 的 `is_video`(toggle 时写、`PlayerState.isVideo` 跨 binder 回读):按 uri.scheme 判断会「只能开、关不掉」(用户报的点了不切换);恢复现场也要按快照 uri 还原这个标记。UI 的 MV 开关一律用 `state.isVideo`,别本地 remember(service 的移除+插回会让 mediaId 瞬时变化重置本地态)。
22. **会员态字段名两处不一致**:nav 顶层的 `data.vipStatus` 是权威值,嵌套 `data.vip` 对象里却叫 `status`(不是 `vipStatus`)。只查 `vip.vipStatus` 会让大会员恒被判成普通用户(UI 显示「正式会员」/「普通用户(音质上限 192K)」,2026-11-16 用户实测)。取流侧:大会员 + 目标无损优先走 wbi 签名 playurl(nav `wbi_img` 密钥缓存 12h),失败回退旧端点。
23. **切音质不能只 `prepare()`**:ExoPlayer 已缓存的 MediaSource 不会按新设置重新取链。必须 service 侧 remove+add 当前项(命令 `avsong.RELOAD_CURRENT`,复用 MV 切换的 remove+add 逻辑),保留进度与 `is_video` 标记;离线 `file://` 直接跳过。新增音质/码率类设置的入口都要调 `viewModel.reloadCurrentForQuality()`。
24. **错误自愈分工**:Service 有下一首时自愈——非网络错误延迟 1.2s 自动跳(连续 3 首失败停)、断网原地等网络恢复后 `prepare+play`;UI 只在 `!PlayerState.hasNext` 时弹「重试」Snackbar。⚠ 断网绝不能跳下一首,否则整队会被跳空;网络恢复回调要判 `playWhenReady`,别把用户主动暂停变成自动播放。
25. **队列快照缓存**:`PlayerController.playerState()` 的 queue 只在 `EVENT_TIMELINE_CHANGED`/`EVENT_SHUFFLE_MODE_ENABLED_CHANGED` 时重建(978 首队列每次事件全量跨 binder 读太贵)。新增队列增删/移动入口必须确认会触发 timeline 事件,否则队列抽屉不刷新。
26. **自定义 session 命令要注册两处**:`onConnect` 的 AvailableSessionCommands + `onCustomCommand` 分支缺一不可;漏注册时 `sendCustomCommand` 静默失败,表现为「点了没反应」。现有:`TOGGLE_VIDEO`、`RELOAD_CURRENT`。
27. **读下载曲封面用 `DownloadedStore.coverFor(track)`**:下载完成会把封面落盘到 `files/covers/<bvid>.jpg` 并优先返回本地 URI;直接读 `track.coverUrl` 的旧记录是远程 URL,断网/Coil 缓存淘汰后就是灰块。删除下载时要连本地封面一起删。
28. **冷启动恢复现场 = 暂停态,不自动续播**(2026-12-06 真机用户反馈「退出重开自己响起来」):`restore()` 只 setMediaItems + prepare,新建 ExoPlayer 的 `playWhenReady` 恒 false。⚠ 恢复流程里**绝不能调 `pause()`**——会触发 `IS_PLAYING_CHANGED` → `saveSnapshot`,而 prepare 完成前 `currentPosition=0`,把快照里的真实进度覆盖成 0;恢复期间靠 `restoring` 标志屏蔽落盘。另:**稳定播放期间 ExoPlayer 不发任何事件**,只靠 `persistenceListener` 保存的话最后一次落盘永远停在「刚开始播」(position≈0),播放中被杀重开进度回开头——进度靠 `startPeriodicSave` 每 3s 落盘(必须跑 `fadeScope`/Main,读 `isPlaying`/`currentPosition` 不能在 IO 的 `scope` 上)。`force-stop` 不走 `onDestroy`,别指望退出前那次保存。验证手段:`adb shell run-as dev.avsong cat files/datastore/playback_state.preferences_pb` 读快照 JSON(`positionMs` 缺失 = 值为 0,`encodeDefaults=false` 会省略默认值)。
29. **应用内自更新必须按版本号认包**(2026-10-17 踩过):下载落地文件名要带版本(`update-<ver>.apk`),`install()` 只装目标版本;固定名 `update.apk` 会让上次残留的旧包被当成本次的包,装完系统报「已安装相同版本」。下载态 `done` 是进程内单例残留,复用它直接 install 同样会装错版本——装完必须复位 `idle`。
30. **首页滚筒的弧心 = 视口高度 × 0.5**:任何让 Scaffold 内容区高度突变的显隐操作都会让弧心/焦点行瞬移,表现为滚筒抖动(2026-12-23 用户反馈:打开播放详情面板时底栏与迷你条同时从 bottomBar 移除,内容区突然变高约 130dp)。播放面板是覆盖全屏的不透明层,底栏留在下面被盖住即可,不要在面板显隐时增删 bottomBar;若确实必须隐藏,也要等面板动画完全覆盖后再改状态。
31. **QQ 音乐搜索用 `search_cp` 不用 `client_search_cp`**:后者实测会偶发 HTTP 500(2026-12-23);`search_cp` 返回旧字段 `songmid/songid/songname/interval/singer[].name`,`songname_hilight` 带 HTML 高亮标签不可用。歌词走 `u.y.qq.com/cgi-bin/musicu.fcg` 的 `GetPlayLyricInfo`,`lyric`/`trans` 均 base64,`trans` 无翻译行是 `//` 占位;详见 docs/bilibili-api.md §10c。
32. **MV 只作用于当前曲(切走再切回必须回纯音频)**:toggle 会原地改写队列项的 `is_video`/scheme,仅靠离开时 `replaceMediaItem` 清非当前项在「播放态」偶发仍会被 ExoPlayer 缓存的旧 MediaSource 带回 is_video(用户实测:切下一首再上一首又变 MV)。`MusicService` 现在同时做:① `videoCleanupListener` 在 `onMediaItemTransition` 清非当前项;② 记录 `expectedVideoMediaId`(显式 toggle/恢复现场才合法),切进一个未预期却 `is_video=true` 的当前项时强制 `fallbackVideoToAudio(notice=null)` 原地重建音频;③ toggle/fallback 的 remove+add 期间用 `mutatingVideoItem` 屏蔽自己的 transition 事件,防误清/死循环。
