# ROADMAP

> 完成一项就把它从列表里删掉,并在 AGENTS.md「当前状态」更新一句。保持本文件短。

## 已完成(2026-10-07)

- [x] 骨架:AGP8.13/Gradle8.14/Compose BOM 2026.06/Media3 1.11,中文路径绕过
- [x] 数据层:spi buvid、搜索(video)、热歌榜、view 补 cid、playurl 取 192K 直链
- [x] 播放:MediaSessionService 前台服务、通知栏/媒体键、迷你条、全屏播放页、进度 ticker
- [x] 直链过期自愈:`bili://` scheme + ResolvingDataSource 现取现用
- [x] 双设备实测:MuMu(API32)+ AVD(API36),榜单/搜索/播放/后台/通知全通过
- [x] 扫码登录:passport 域 generate/poll、Set-Cookie 提取、DataStore 持久化、nav 资料、登录页 UI(二维码+状态机+退出)。**已真实账号验证**:扫码成功、用户名显示、重启后登录态保持
- [x] 播放失败可见化:PlayerState.error(取 playerError.cause)+ 全局 Snackbar(带"重试"动作 → prepare+play 重新走 resolver 取新链)
- [x] 音质文案修正:实测普通登录用户仍 192K 封顶(非 320K),仅大会员更高;登录页文案已按此更新
- [x] 歌词:网易云公开接口(歌名+歌手搜索→LRC→解析→高亮滚动→点击 seek),播放页点封面切换。MuMu 实测通过(配方见 docs/bilibili-api.md §10)
- [x] 播放队列页:PlayerState 队列快照 + QueueScreen(当前项高亮/点击跳转/X 移除),播放页右上入口。MuMu 实测通过(跳转✓ 移除 20→19✓)
- [x] 收藏夹=歌单(借鉴 BiliTune):FavoriteRepository(读/写,写带 csrf)+ 我的音乐页(我创建的/订阅的)+ 收藏夹内容页(分页/播放全部/移除)+ 播放页收藏弹窗(状态回显/勾选加入移出/内联新建)。MuMu 实测读写全通过。配方见 docs/bilibili-api.md §11
- [x] 时长格式修复:formatClock 支持小时(65h 合集不再显示 3926:17)
- [x] 歌词多源升级(借鉴 BiliTune):B站AI字幕(登录态命中)→ bgm_info 增强 → 网易云多候选+时长校验,配方见 docs/bilibili-api.md §10b。MuMu 实测两条路径均通过
- [x] 搜索体验包(借鉴 BiliTune):BV/av/分享链接直达、结果分页上拉加载、本地搜索历史 chips(DataStore)。⚠ 搜索建议端点实测 code:3 不稳定,未做。配方见 §12
- [x] 播放健壮性包(借鉴 BiliTune):① 现场恢复(队列+进度+模式 DataStore 快照,force-stop 重启**恢复现场但暂停、不自动续播**,MuMu 实测通过);② CDN 备用换源(resolver 时间窗口启发式,错误快速重试才轮换 backupUrl);③ FLAC/杜比选路(fnval=4048,优先级 flac>dolby>最高带宽,含 dolby.audio=null 崩溃修复)
- [x] Coil 磁盘缓存:AvSongApp 实现 SingletonImageLoader.Factory,diskCache(cacheDir/image_cache,2% 上限)。实测重启封面零网络请求(缓存命中)
- [x] 双语歌词:网易云 tlyric 字段按时间戳就近合并进 LyricLine.sub,LyricView 原文下方渲染翻译行。Coldplay《Yellow》实测中英对照正确
- [x] 队列重排:QueueScreen 上下移按钮 + PlayerController.moveItem(Media3 moveMediaItem,自动保持当前播放项)。⚠ 手动 seekTo 会跳歌(见 AGENTS 陷阱#13)。真拖拽未做(复杂度高、收益低,BiliTune 也未做)
- [x] 首页发现区五源(2026-10-09):热歌榜(原有)+ **推荐**(rcmd)/**热门**(popular,可翻页)/**排行**(ranking/v2 rid=3 音乐区)/**最近播放**(history/cursor,需登录)。胶囊切换 + 内存缓存 + 下拉刷新;**最近播放支持续播**(progress → setMediaItems 起播位置)。MuMu 五源逐个实测通过(翻页到 60+ 条、续播起播在 26s)。配方见 docs/bilibili-api.md §13
- [x] UP 主合集=歌单(2026-10-10):「我的」页「合集」区,粘贴 `space.bilibili.com/<mid>/lists/<sid>` 链接添加,DataStore 本地持久化,合集内容页(只读分页/播放全部/单曲点播)。978 首大合集实测:meta 回显、翻页加载、整队入列连播全通过。B 站无「订阅合集」列表接口(自建合集才走 seasons_series_list),故本地订阅方案。⚠ type=series(系列)未接。配方见 docs/bilibili-api.md §14
- [x] 已下载离线曲库(2026-10-13,核心链路):下载文件名带 bvid 前缀(修同名覆盖)+ DownloadedStore 元数据 + 「我的」页「已下载」入口 + DownloadedScreen(浏览/播放/删除,长按菜单 onRemove+模态确认)+ 清理缓存行显示大小。file:// 离线播放打通(DefaultDataSource 分发 + 现场快照 uri 字段),MuMu 实测断网 force-stop 重启恢复现场通过;孤儿扫描双向同步(外部删文件计数不虚高、旧版无 bvid 文件不丢歌)。剩:下载并发队列/进度/取消、目录可选、共享目录(见下)
- [x] 会话失效正确清理 + 退出登录移入设置卡(2026-10-13):`QrLogin.fetchProfileResult()` 三态(Ok/Invalid/Error),服务端 -101 时清本地登录态退回未登录 UI(修前会把 uname 覆盖成空串、face/vip 删掉,停在「? + Lv0 + 硬币 0」半坏状态);退出登录从账户头图标改为设置卡末行(仅登录时渲染 + 确认弹窗)
- [x] 收藏夹详情队列补全 + 已下载页搜索 + 睡眠定时(2026-10-14):收藏夹 playWithFill(与合集同构,修「25 首收藏夹只播 20 首」);下载页顶栏放大镜本地搜索(标题/歌手,空态提示);睡眠定时在「我的」页播放组(行内展开,到点 pause 不 toggle,内存态不持久化)。MuMu 实测:定时回显/倒计时走动/取消归位、下载页搜索命中与空态均通过
- [x] Cookie 续期(2026-10-13,已端到端实测):`data/auth/CookieRefresh.kt` — cookie/info → RSA(⚠ 用服务端 timestamp + 显式 MGF1-SHA256,否则 404)→ correspond(gzip 解压抠 refresh_csrf)→ refresh → confirm。`ac_time_value` 取自扫码轮询响应的 `data.refresh_token` 平级字段(不在 url 里)。配方见 docs/bilibili-api.md §15。**MuMu 实测**:设备上真实跑通续期,三件套 + 令牌全部轮换,新 Cookie 调 nav 返回 isLogin=true;无令牌/网络失败均优雅降级不动登录态

## 下一步(按推荐顺序)

1. **大会员账号实测音质升级**(需有大会员的账号):登录后 playurl 是否返回 30251/FLAC;选路代码已就位(§5)。2026-10-13 MuMu 已补测普通账号侧:四档弹窗选择 + pickStream 选路端到端 picked=30216/30232/30280、LOSSLESS 无 flac/dolby 落回 30280;只缺真实 VIP 验证
2. **下载体验包**(2026-11-15 完成):① ~~任务队列(进度/暂停/取消/并发上限)~~ 已做(并发可调 1~3 + 暂停/续传 + 取消/重试);② **下载目录可选**(默认应用私有;挪到共享 MUSIC 目录需 SAF/content URI,整条存储链要改)未做;③ ~~暂停~~ 已做(含 Range 续传)
3. **搜索建议**(s.search.bilibili.com/main/suggest 实测 code:3,需逆向签名参数,暂缓)
4. ~~播放速率调节~~(已做,设置卡内)
5. **沉浸页/横屏**(借鉴 BiliTune 桌面端观感,纯安卓可做全屏封面旋转;MV 画面层 2026-11-14 已落,横屏可复用)

## 2026-11-14 新增(已实测)

- [x] **相似歌曲电台**(播放页电台键):archive/related 40 条整队替换随机起播
- [x] **MV 画面播放**(播放页 SmartDisplay 键):bili-mv:// 合成源(MergingMediaSource)+ 自定义 session command 切换 + SurfaceView 16:9 渲染;匿名 480P(avc 优先)
- [x] 并行会话(此前已落,本日核对):LRCLIB 歌词第三源 + 歌词换源弹窗、下载进度/取消/重试 UI(串行 worker)

## 2026-11-15 新增

- [x] **MV 切源 loading**:视频轨未配置(videoWidth=0)或缓冲中,画面层显示「MV 加载中」占位
- [x] **搜索页热词**:取音乐中心综合榜前 10 首歌名(全站热搜全是电竞/时政,已弃用),序号 chips,点词即搜并进历史
- [x] **MV 全屏/横屏**:画面层右下角进入,锁横屏 + 隐藏系统栏,× / 返回键退出(显式回竖屏)
- [x] **下载并发/暂停/续传**:设置「下载并发」1~3;暂停保留半成品,恢复走 Range(206 追加 / 200 重下 / 416 重来),完成后改名入库

## 技术债

- [x] ~~登录入口不统一~~(已统一走 `LoginEntryDialog` 弹窗,旧整页 `LoginScreen`/`Routes.LOGIN` 已删)
- [x] ~~未连接时指令乱序~~(2026-11-15 排队路径加 `commandMutex` 串行;已连接路径仍是同步执行,混合场景的极端交错低频)
- [x] ~~纯逻辑单测~~(2026-11-30):`app/src/test` 覆盖选流/时长/直达解析/LRC 解析与双语合并/WBI 签名;`./gradlew.bat testDebugUnitTest`
- [x] ~~WbiSign 全链路接入~~(2026-12-06):大会员 + 目标无损优先走带签名的 `/x/player/wbi/playurl`(nav `wbi_img` 密钥缓存 12h),失败回退旧端点;匿名/非无损不签名。`BiliSongRepository.playUrlBlocking`/`wbiPlayUrlBlocking`
- [ ] `FakeSongRepository` 仅测试链路;若 CI 化考虑加 fake 驱动 UI 测试
- [x] ~~release 构建未验证~~(2026-11-30):R8 + shrinkResources 已开,`assembleRelease` 产出 ~17MB(debug 40MB),MuMu 安装/启动/恢复播放冒烟通过;正式发布前仍需全功能真机回归
- [ ] 无应用图标自适应蒙版细节(目前音符前景 + 纯色底,够用)

## 长期想法(不承诺)

- 歌单/收藏本地持久化(DataStore)
- 定时关闭、睡眠模式
- 车机/Android Auto(Media3 天然支持,需 manifest 加 browsable 意图)
- 视频源 MV 画面播放(ExoPlayer 已能解码,缺全屏画面层)
