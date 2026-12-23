# 功能与交互规范(现行)

> 本文件记录当前已实现的用户可见行为与设计约束(界面/交互/数据口径)。
> 工程硬坑见 [PITFALLS.md](PITFALLS.md),B 站接口配方见 [bilibili-api.md](bilibili-api.md),历史决策见 git log。
> 维护约定:只写现行规则,不写演变史;改功能时同步更新对应段落。

已实测通过:搜索/榜单/点播/迷你条/播放面板/后台通知/媒体键/bili:// 自愈/扫码登录/歌词多源/收藏夹/合集/本地歌单/下载离线播放/队列抽屉。功能验收记录写 git log;现行行为以本文档为准,改功能时同步更新对应段落。

## 全局视觉约束(用户明确要求,新增视觉元素前先看)

- **纯色扁平:禁渐变、禁阴影(elevation/dropShadow)、禁边框**。显式例外仅两处:歌单卡封面底部黑纱渐变(保证白色图标可读)、会员徽章描边。
- 图标一律裸图标无圆底(CircleButton 已删);色板/历史 chip/× 等小控件 `clickable(indication = null)`——裸 Icon+clickable 的默认涟漪是方形底,难看。
- 黄色品牌色仅深色模式;浅色 primary 用压深变体(柠檬黄浅色 `#7E7000`)。深浅两态都由 seed 色相派生(`ThemeStore.ThemeState(dark, seed, customHue)`),换配色只动 `ui/theme/Theme.kt`。
- 字体 Noto Sans SC 变量字体(`res/font/`,17.7MB):**必须单文件同时覆盖 CJK+拉丁**——Latin-only 字体缺 CJK 字形,系统回退字体不认 wght 轴,`FontWeight.Bold` 对中文完全失效(踩过)。换字体=替换 TTF + `Type.kt` 一处。
- 反馈提示统一 `ThemedNoticeHost`(`ui/common/ThemedNotice.kt`,透明 Dialog 窗口,FLAG_NOT_FOCUSABLE|NOT_TOUCHABLE,不压暗不挡触摸),系统 Toast 已清零。当初不用 Snackbar/Toast 就是因为队列抽屉是独立窗口会盖住它们——别换回去。
- 状态栏图标明暗由 MainActivity `isAppearanceLightStatusBars` 跟随主题(enableEdgeToEdge 默认判定只看系统,不够用)。
- **播放页固定深色**(2026-11-15 用户反馈后定):PlayerScreen 在 AvSongApp 里用 `AvSongTheme(dark = true, seed, customHue)` 单独包一层——封面/视频底上本来就铺黑纱,浅色主题下奶白卡片 + 深橄榄主色(高亮歌词/播放键)叠上去又脏又低对比。面板存在期间状态栏图标切亮色(`appDark` 参数,销毁时按 app 主题恢复),全局其它页面仍是浅色。

## 主题与设置

- 色板+色相轮盘走 ModalBottomSheet,**不自动关**(逐色预览);轮盘拖动 `previewHue` 只改内存、松手 `persistHue` 落盘(每帧写盘太重)。
- 设置卡在「我的」页,展开后进 `PlaybackSettingsScreen`(音质/历史上限/全局倍速/交叉淡入淡出/睡眠定时/热评展示/开启MV功能/下载并发);选项用 `SettingsExpandableItem` **行内展开**(用户否掉了弹抽屉样式),同一时间只展开一项。**「开启MV功能」默认关闭**:开启后进入播放详情页/切歌时自动为当前曲打开 MV 画面(手动「⋮ → MV 画面」始终可用,不受此开关限制);MV 开启后 10s 内视频轨未配置或持续缓冲,或播放报错,会自动切回当前曲纯音频、不跳下一首。
- **默认音质 = 无损 FLAC**:大会员直接拿 flac/dolby;非大会员或无无损源的歌在 `pickStream` 自动降级到可用最高(192K),不比旧默认差,也省得大会员手动切。大会员取流优先 wbi 签名端点(见陷阱 22)。**改设置立即生效**:设置页写 `SettingsStore` 后调 `viewModel.reloadCurrentForQuality()` → service remove+add 当前项换 resolver(陷阱 23),离线曲静默跳过。
- 倍速只有一份全局值 `SettingsStore.playbackSpeed`(网易云式逻辑:播放页「⋮ → 倍速播放」抽屉和播放设置改的是同一个值,所有歌曲共用,持久化)。App 启动 collect settings **必须 `launch(Dispatchers.Main)`**——appScope 是 Dispatchers.Default,MediaController 跨线程调 `setPlaybackSpeed` 直接 IllegalStateException 崩(踩过)。
- 睡眠定时只存内存不持久化(睡醒残留倒计时比丢设置更糟);到点只 pause 不 toggle,否则恰好暂停时被反手起播。
- 硬币数是 nav 的 `data.money`,`data.coin` 是 B 币余额常缺省(docs §9);进「我的」tab 静默刷一次资料(只刷一次防 collect 循环)。
- **会话失效三分**(`QrLogin.fetchProfileResult()`):`Ok` 更新资料 / `Invalid`(-101 或 isLogin=false)清会话退未登录 / `Error`(网络、-412)保留会话下次再试。⚠ 网络失败绝不能判为未登录,会把还能用的登录误踢掉。

## 播放与队列

- 点歌行为:**列表点行 = `playNow`(插当前曲后一位立即播,已在队列跳播,不换队列)**;「播放全部/随机播放」= 整队替换。两种意图各有入口,别混。
- **相似歌曲电台**(播放页信息卡电台键,2026-11-14):`archive/related?bvid=` 匿名 40 条(data 裸数组,字段与 view 系同构,复用 VideoItem)→ 过滤自己 → `playQueueShuffled` **整队替换**(换台语义,不是插播);空/失败只提示不换队。
- **MV 画面播放**(顶栏「⋮」菜单项,2026-11-14;也可在播放设置开启「开启MV功能」进入播放页自动打开):开关 = 自定义 session command `avsong.TOGGLE_VIDEO`(陷阱 17/18)→ service 端**逐曲「移除+原位插回」**:pause → removeMediaItem → addMediaItem(uri 翻转 bili://↔bili-mv://)→ 按 mediaId(bvid)找新 index → seekTo(原进度) → 续播。**只作用于当前曲**:service 的 `videoCleanupListener` 在 `onMediaItemTransition` 时把非当前项的 `is_video`/`bili-mv://` 恢复为纯音频项,所以切走再切回来不会仍是 MV(想再看需手动再开一次;若开启了「开启MV功能」自动模式则切回时仍会自动开)。⚠ shuffle 队列下 **replaceMediaItem 必然重排跳歌**(三种姿势全踩:逐曲 replace 甩飞当前项;整队 setMediaItems 异步读旧值+甩飞;同 uri replace 复用旧源黑屏/加 nonce 卡 buffering)——remove+add 的「remove 瞬间自动前移」由 pause 抑制,插回按 bvid 定位不受 shuffle order 影响。关 MV 时 UI 先摘 surface 再发命令,否则 renderer 移除延迟期间 SurfaceView 残帧盖住恢复的封面(实测)。视频流选路:avc 编码优先(兼容性)、**取 playurl 返回的最高档**(登录自动 1080P,匿名 480P),`BiliSongRepository.videoUrlsBlocking`。画面层在 PlayerScreen:`mvActive = state.isVideo`(metadata extras 回读,**见陷阱 21**,不做本地 remember)驱动 SurfaceView 居中于顶栏与卡片之间(padding bottom 300dp,全屏居中会被信息卡压住下沿);比例用 ExoPlayer 真实 VideoSize(videoWidth/Height 经 PlayerState 流,固定 16:9 会压扁非 16:9 源);**MV 态跳过封面背景层**(封面图会盖住 SurfaceView 的视频);Surface 双保险 = holder callback(destroyed 摘)+ LaunchedEffect(mvActive, currentMediaId, isBuffering, isPlaying) 重发(renderer 重建后 holder 不再回调 created,不补挂就黑屏);MV+歌词同屏 = 歌词态上半区视频条(weight 0.62)+歌词区(weight 0.38,自带深纱 0.72 保白字可读)。切源/缓冲期(`state.isVideo && (videoWidth<=0 || isBuffering)`)画面层盖「MV 加载中」占位——视频轨配置前那块是黑的,不提示会被当成点了没反应。**MV 失败自动回退**:service 的 `onPlayerError` 遇到 MV 项时不走普通自动跳歌,原位切回 `bili://` 当前曲并提示「MV 加载失败,已切回音频」;另外 UI 侧若 10s 未出画面(`videoWidth=0` 或持续缓冲)也调用 toggle 切回纯音频(应对视频轨一直加载中的情况)。**MV 全屏**(画面层右下角 ⛶):全屏层只留画面(顶栏/卡片/歌词全被盖住),进全屏锁 `SENSOR_LANDSCAPE` + 隐藏系统栏,退出(右上 × / 返回键)显式回 `PORTRAIT`——推 UNSPECIFIED 在「自动旋转关闭」的设备上会永远停在横屏(实测);`MainActivity` 加了 `configChanges`(不接管旋转会重建 Activity 清掉面板/歌词态),两个条状视频层在 `mvFullscreen` 时停止组合,保证同时只有一个 SurfaceView。
- 播放队列唯一入口 = 迷你条/播放页的队列抽屉(ModalBottomSheet,双 tab「当前播放/历史播放」),无独立队列页。历史播放 = 本地 `PlayHistoryStore`,**不用 B 站 history 接口**(那是观看历史,app 播放不上报)。
- **点当前曲 = 暂停/续播**(2026-10-17):队列抽屉两个 tab + 独立播放历史页统一走 `playPause()`。⚠ `playFromHistory` 会 `seekTo(idx, 0)` 从头重播,绝不能用于当前曲(用户报的「点历史里的当前曲又重播」根因)。判断用 `songs[index].mediaId == currentMediaId`。
- **列表行不显示序号**(2026-10-17 用户要求):首页榜单、队列抽屉、歌单详情一律去掉 01/02 序号。当前曲的播放态**叠在封面上**(黑纱 0.45 + 白音波条/白三角),**不要单占行首一列**——单列会让当前曲整行右移、与其它行错位(用户点名不协调)。`SongList`/`SongRow` 的 `rank` 参数已整条删除。
- 队列补全(`playWithFill`):已加载页立即播,剩余页后台逐批 `appendSongsToQueue`。⚠ 三重护栏缺一不可:查真 `_loadingAll` flow(有 UiState 同名字段永远 false,勿用)、`PlayerController.session` 代次(playQueue/clearQueue 自增,代次变了补全立即中止)、append 按 mediaId 去重(幂等)。978 首合集曾并发涨到 1716 首的教训。
- **补全进行中的点击不能被护栏静默吞掉**:详情页 onPlay 三分流——搜索过滤子集(引用不等)→ 整队播;`loadingAll` 进行中 → 单首 playNow;否则 playWithFill。onShuffle 同理(进行中 = 已加载部分 shuffled 整队替换)。
- 歌单详情头部「播放」= 整队替换(`playWithFill(replace=true)`);**点行仍是插播不换队**(用户定的交互)。
- 显式队列操作按 mediaId 去重:playNext 已在队列 = 重插到当前曲后;addToQueue 已在队列 = 不加。连点长按堆出一串重复歌的教训。
- ⚠ 开 shuffle 必须把 repeatMode 从 ONE 拉回 ALL——ExoPlayer 里 ONE 优先级高于 shuffle,否则「当前曲无限循环」(`cyclePlayMode` 和 `toggleShuffle` 都有此防护,新入口也要做)。
- 交叉淡入淡出手写(Media3 1.x 无 crossfade API):曲末按设置 `crossfadeMs`(0=关闭,默认 6s)渐弱→自动切换→2.5s 渐强;⚠ 只有「确实渐弱过」(`crossfadeFrom != null`)才做渐强——否则(时长未知/中途起播/功能关闭)会把新曲开头置 0 静音;渐强必须挂 `onMediaItemTransition(reason=AUTO)`——`onPlayWhenReadyChanged` 自动切歌时不触发(踩过,表现为切歌后没声音);单曲循环同一首不算切歌;手动切歌/暂停/seek 立即回满音量。
- **播放错误自愈(service 侧,UI 关着也生效)**:有下一首时,非网络错误延迟 1.2s 自动跳(提示「已自动跳过」,连续 3 首失败停止);断网不跳,原地等网络恢复后 `prepare+play`(提示「网络已恢复」)。UI 只在 `!state.hasNext` 时弹带「重试」的 Snackbar,避免和自愈抢戏。service→UI 的提示走进程内 `PlaybackNotices`(SharedFlow),由 MainViewModel 并入全局提示条。
- 歌单卡片播放三态高亮:MainViewModel `markPlayingPlaylist("folder:<id>"/"collection:<seasonId>"/"local:<id>")`,player 状态必须**以参数传入**组合(无参普通函数不会重组,实测)。⚠ B 站接口无播放数,卡片徽标放**项数**(media_count/total)。

## 播放页与迷你条

- 播放页 = 组合内 `AnimatedVisibility` 上滑覆盖面板(AvSongApp 里 Scaffold 外层 Box),**非导航页、非 ModalBottomSheet**(实测透明容器+全屏内容的 ModalBottomSheet 不接收任何输入);`BackHandler` 收起;**根节点必须 `clickable(null-indication){}` 消费点击**,否则点击/拖动穿透到后面内容(误切歌、误导航)。
- 信息卡/控制卡 = blur(3dp) 封面 + `surfaceContainerHigh.copy(alpha = dark 0.85f / 浅 0.92f)`;进度条 = WaveformSeekBar 44 根伪随机竖条,已播部分 `clipRect` 像素级裁剪,拖动中只显示预览、松手才 seek;控制键裸白图标(浅色下经 `CompositionLocalProvider(LocalContentColor)` 注入 onSurface)。
- **封面区手势**:下滑收起面板(阈值 120dp)、左右滑切歌(阈值 72dp)。手势挂在背景封面 `Box` 上,只接卡片/歌词没盖住的空白区域——别挂根节点,否则会抢歌词滚动/进度条拖动;右滑走 `previousItem()`(`seekToPreviousMediaItem`),**不用** `previous()`(Media3 在播放 >3s 时是先回开头,手势用户会以为没切)。
- **爱心(收藏态)= 双区合并判定** `favCheckedBili || 本地歌单任一含当前曲`(本地半区从 localPlaylistsState 实时派生;弹窗 onDismissWithState 只回写 B 站半区)。(2026-10-15 补:**乐观更新**——点击即置 favCheckedBili=false 爱心秒灭,`unfavoriteEverywhere` 完成后经 `unfavResult`(bvid→B 站半区是否仍亮)StateFlow 校正,B 站失败回滚为亮;**爱心键 combinedClickable 必须 indication=null**——默认方形涟漪在爱心上很难看(用户实测点名,与全局「小控件裸点无涟漪」约定一致)) 亮爱心点击 = **一键取消收藏**(`unfavoriteEverywhere(bvid)`:B 站所有收藏夹 + 所有本地歌单,需登录;未登录 B 站半区失败本地半区仍生效);灭 = 弹「收藏到」双区弹窗;**长按 = 无论状态都弹管理弹窗**(combinedClickable 需 ExperimentalFoundationApi)。
- **歌单中心定版(2026-12-06 现行)= 两级 tab + 两列封面画廊**——顶部**两个大 tab**(左对齐文字式:「网络歌单」「本地歌单」)+ 右上「+」(网络=新建收藏夹/添加合集,本地=新建本地歌单);网络歌单 tab 内按**分区标题**(合集/收藏夹)分组,内容一律**两列竖版封面卡** `PlaylistCard`(`LazyVerticalGrid(GridCells.Fixed(2))`,56dp→竖版宽高比 `PLAYLIST_COVER_ASPECT_RATIO=0.74`;固定微旋姿态 `playlistBookPose`;封面底部黑纱上放播放键,当前歌单换音波条/播放三角,点击=暂停/续播;长按弹菜单)。卡片封面经 `PlaylistSharedElement` 与详情页头部做共享转场(key=`playlist-cover:<type>:<id>`,路由 query 带 `cover` 兜底首屏封面)。⚠ 旧规则曾写「列表行 PlaylistRow/LazyColumn」,2026-12-06 已整版替换为封面画廊,不要再改回列表行;修改此页务必同时核对 `SkeletonPlaylistGrid` 骨架与 `PlaylistSharedElement` 的 key 一致。

- **歌单详情多选(2026-10-15 四改定版)= 原地多选,页面结构不变**——用户三次否掉(常驻勾选圈/换顶栏「已选N/M」界面):最终形态=头部「多选」胶囊是**开关**(点亮变黄+文案「完成」),进入后**只有行前出现勾选圈 + 底部浮出操作栏**,顶栏/头部封面/播放下载胶囊全部保持原样,看起来就是「同一页多了一列勾选框」。操作栏=计数行(已选 N 首 + 全选/反选)+ 等宽按钮行(下载/收藏/下一首/入队/移除);MultiSelectTopBar 已删。⚠ 教训:**批量操作不要换页面骨架**(换顶栏/隐藏头部会被感知成跳转新页面);行内勾选圈与行点击分离用「外层 Row 无点击 + 内层 Row combinedClickable」。

- **歌单详情多选模式(2026-10-15 加)**:`PlaylistDetailContent` 内置完整多选态——入口=顶栏 ⋮「批量管理」(队列抽屉另有并行会话同日做的队列版多选,两套入口共享 BatchFavoriteDialog)。多选态:顶栏=「已选 N/M+全选/反选」,行序号位变圆形勾选框(点行=切换选中,不触发播放),头部/进度行/定位钮隐藏,底部浮 BatchActionBar(下载/收藏/下一首/入队/移除,纯色圆角胶囊)。要点:① 范围=已加载部分(不为多选拉全量);② 批量收藏=BatchFavoriteDialog 勾夹组合 →`MainViewModel.favoriteSongs(songs, folderIds)`(逐首 fetchAid→modify,300ms 间隔防 -412,resource/deal 幂等;与 favoriteFromQueue 同构,Song 版);③ 批量下一首播放=`playNextBatch`(按列表顺序逐首 playNext,保持相对顺序);④ 批量下载走现成 downloadAll(Manager 去重);⑤ 移除键按歌单类型传(onRemove/removeLabel)。三个详情页签名新增 onPlayNextBatch/onAddToQueueBatch/onFavoriteBatch/onDownloadAll;LibraryViewModel 三处 favRepo 由 private 改 val(详情页弹窗要用)。
- **歌单详情头部三胶囊(2026-10-15 用户改版)= 播放(黄)/下载/多选**——「随机播放」胶囊删除(用户:完全不需要;随机仍可从队列抽屉模式胶囊开)。DetailHeader 签名相应变为onPlayAll/onDownloadAll/onEnterSelect;PlaylistDetailContent 参数加 onDownloadAllParam(整队下载)。⚠ 多选底部 BatchActionBar 必须纵向紧凑(计数行+**等宽**按钮行,Modifier.weight(1f)):首版横排+横向滚动在 360dp 窄屏把「下载/移除」挤出可视区(用户实测只见三个键),且移除键文案别做removePrefix 拼接,直接传「移除」。
- **歌单详情简介上屏 + 头部下载(2026-10-15)**:① 收藏夹简介在 `resource/list` 响应的`data.info.intro`(**每页都带**,FavResourceInfo DTO;不需要为简介另发请求);合集简介在`seasons_archives_list` 的 `meta.intro`(SeasonMeta)。链路:FavResourceListData.info →FolderContents.intro → FolderContentViewModel.UiState;SeasonMeta.intro → Meta.intro →CollectionContentViewModel.UiState。详情页 subtitle 渲染(合集=UP 名 · 简介拼接,收藏夹=简介)。本地歌单无简介(纯本地无此概念)。② 头部「下载」胶囊 = `PlaylistDetailContent.onDownloadAllParam`(整队入下载队列),三详情页接各自 onDownloadAll —— 首版忘了传参,点了没反应(共享组件签名带默认值的老坑:编译不报错、静默无动作)。
- **换歌词源 / 歌词时间调整 = 顶栏「⋮」菜单里的两个独立入口**(2026-11-15 用户定版,替换掉贴歌词区右上角的 SwapHoriz 悬浮侧栏):点「换歌词源」弹**抽屉**(网易云/QQ音乐/lrclib/B站字幕候选 + 手动搜索,点选即应用);点「歌词时间调整」**自动切歌词态**并显示网易云式**右边缘竖条**(紧贴右边缘,42dp 宽、四格:`-0.5s` / `还原` / `+0.5s` / `×`;不弹抽屉、不压暗歌词、不挡底部控制):点按直接调用 `MainViewModel.setLyricOffset`(在 `_state.update` 内按最新 offsetMs 算增量),歌词高亮实时跟随,并弹主题提示「歌词延后/提前 0.5 秒」「歌词时间已还原」;**符号按网易云实测约定:`-0.5s` = 歌词延后(offsetMs 负、行时间戳变晚),`+0.5s` = 歌词提前(offsetMs 正、行时间戳变早)**;偏移非 0 时「还原」高亮,`×`/返回键退出调整。候选列表用 `heightIn(max=380.dp)+verticalScroll` 防长列表把抽屉顶满屏。两入口都只在有当前曲时显示。歌词源顺序固定:网易云 → QQ音乐 → lrclib → B站字幕(自动选源与换源抽屉都按此顺序;前三个第三方库均带 ±15s 时长校验,QQ 配方见 docs/bilibili-api.md §10c)。网易云/QQ 无严格命中时,换源抽屉末尾追加最近候选并标「时长不符 -19s」,仅供手选,自动选源不采用。
- **歌词高亮两处易踩**:① 当前色用品牌黄(白 vs 灰在小视口对比不足);② graphicsLayer 弧度衰减(alpha 最高降 72%)对**当前行豁免**——衰减叠在黄色上会暗得像有遮罩(用户实测「高亮还是很暗」)。
- **歌词滚动居中 = `contentPadding = 视口半高` + `animateScrollToItem(idx, 实测行高/2)`**(2026-11-15 实测修正):`scrollOffset` 是「滚动距离」不是「上移量」——正值=内容上移、**负值=目标行往下**,`-maxHeight/2` 会把高亮行一路推出视口下缘(整条看不见,踩过;更早的 -40dp 版只是沉到下半,方向同样错)。行高不可预算(长句换行/有无译文),必须先量;切行瞬间量到的可能还是未激活高度,布局落地后要再校一次。LaunchedEffect 必须在 BoxWithConstraints 内(maxHeight 是其作用域属性)。
- 热评弹幕:`ReplyRepository` 拉 `/x/v2/reply/main?type=1&oid=<aid>&mode=3`(docs §16),3 轨道飘过,`SettingsStore.danmakuEnabled` 开关(默认开);不消费点击,不挡封面/歌词手势。**轨道调度仿 B 站**:同轨允许同时飘多条,新弹幕在上一条右缘离开屏幕右缘 + 22dp 间距后即入场(不等上一条完全飘出);每轨固定速度(基准穿屏 5.2–6.6s 随机)、按实际 chip 宽度算时长防追尾,保留首条随机入场与 ±6dp 纵向抖动。**MV+歌词同屏时弹幕不隐藏**:视频条框内叠 2 轨(视频条高度有限,2 轨更透气),只占视频条高度不挡歌词,横向破出 16dp 内边距贴屏幕边;纯歌词态(无 MV)仍隐藏(沉浸阅读)。**固定首页 20 条不翻页**(用户实测拍板:mode=3 第 3 页起混入大量 0 赞低质评论,「热评」语义不成立;翻页游标必须用响应 cursor.next,next=1 自增会原样返回第一页)。评论点赞 = POST /x/v2/reply/action(csrf),回显零成本——响应每条自带 action 字段(0/1),乐观翻转+失败回滚。
- 迷你条与底栏**熔接为一个圆角容器**:迷你条 24dp 上圆角、底栏下圆角、中缝贴合,经 `shape`/`outerPadding` 参数按同屏与否动态传形;播放面板打开时底栏与迷你条保留在组合中、由全屏不透明面板盖住(不要随面板显隐增删 bottomBar,否则 Scaffold 内容高度突变会让首页滚筒弧心抖动,见 PITFALLS #30)。底栏底部外留白:与迷你条熔接 12dp、单独 14dp;图标在 44dp 胶囊内再上移 3dp(与迷你条熔接后下圆角视觉重心偏低,用户反馈)。全局列表 `contentPadding bottom ≥ 120dp` 避让,否则最后一排被裁半截。
- 迷你条播放键带环形进度(Canvas 弧),**图标 18dp + 环 22dp(用户多轮收敛的最终尺寸,别再放大)**;缓冲中(`PlayerState.isBuffering`)换 18dp 小转圈防连点。

## 首页

- **版式 = 整页一个「弧形滚筒」列表**(2026-12-06 用户参考图改版,旧黄色精选轮播 + 榜单两段式已删):`ui/home/WheelSongList.kt`(列表/吸附/焦点行/加载更多)+ `WheelSongRow.kt`(单行)。实现要点:
  - `LazyColumn` 首尾各镜像 `LOOP_MARGIN` 首并回绕(不用 contentPadding),首尾都能滚到正中;
  - 弧形变换分两层,**封面不在倾斜层里**:外层行只做弧线横移(`translationX = d² × 64dp`,正中行最靠左、越往上下越往右退)+ 淡出(`alpha = 1 − |d| × 0.75`);内层「文字 + 播放键」绕左缘中点 `rotationZ = −d × 15°`(上方行左高右低、下方行左低右高,正中行摆正)。⚠ 倾斜挂在整行上会把正圆封面压成椭圆/方角(实测);⚠ 只用 `rotationX` 没有可见的「歪」,必须用 `rotationZ`。变换全在 `graphicsLayer {}` 里读 `listState.layoutInfo` 现算,滚动只重绘不重组(与 `LyricView` 圆柱弧度同一套做法)。
  - **吸附**:松手后把离中线最近的行 `animateScrollBy` 到正中。⚠ 目标行必须在补齐循环**外**锁定一次——每轮重选「最近行」时两行几乎等距会在相邻行间来回跳,稳定停在两行中间(实测偏 30dp)。别用 `animateScrollToItem`(那是行顶对齐视口上缘)。
  - 焦点行(离中线最近)= 歌名加粗 + 行尾播放键;键的语义:当前曲且在播 → 暂停/续播(`onTogglePlayPause`),否则播放该曲。**点任意行 = 播放该曲**(`onPlay(整榜, index)`,不再有 `drop(3)` 偏移)。长按弹菜单(下一首播放/加入队列/收藏/下载),四项与 `SongRow` 一致。
  - 首屏第 0 首居中,上方是镜像的榜单末尾几首(不是空白);初始定位逻辑滚到 startIndex 槽位再精修居中。
- 定位当前播放悬浮钮:榜内无当前曲不出现;`locateInHome` 找不到**静默返回不弹提示**。`onLocate` 现在直接返回整榜下标(无 `-3`);`HomeScreen` 里 `locateRequest` 初值 −1 + 判 `< 0` 跳过,只在点按钮时触发(初值 0 会在每次进首页时白跑一次 `onLocate()`)。
- 下拉刷新 `PullToRefreshBox`:指示器必须自绘纯色圆(`ui/common/RefreshIndicator.kt`,组件库 Indicator 带 elevation 阴影违反禁阴影);空态必须由可滚动容器承载(静态 Column 不产生 nested scroll,「下拉重试」是摆设)。
- 五源机制(MainViewModel `HomeSource`/`homeCache`)保留但 UI 已摘除,首页只展示热歌榜;恢复只需 UI 接线。配方 docs §13(⚠ 五源接口 duration 是秒、入状态前 `distinctBy { it.bvid }` 防 LazyColumn 重复 key 崩溃)。热歌榜翻页「新增为 0 即停」,榜单很长(实测滑 140+ 次仍在加载),属数据源特性。

## 歌单中心与详情页

- 「歌单」tab = 四类歌单:本地歌单 / 合集 / 我创建的 / 收藏的;两列网格卡片(PlaylistCard)。合集 = 本地订阅(`CollectionStore`)∪ B 站「我追的合集」(collected/list 的 type==21 条目,⚠ **`platform=web` 必带**,不带则合集条目不返回);B 站没有「订阅合集列表」接口(自己 mid 查返回的是自建合集)。配方 docs §14。
- 取消订阅 = **先 POST unfav 真取消 B 站侧**(未追过报错则忽略)再删本地订阅,否则会"复活";删除/取消成功后 `onBack()`,歌单页在返回回调里 `refreshIfLoaded()` 拉新。删除失败不再静默(就地红字/弹窗报 `actionError`)。
- 详情页(收藏夹/合集/本地)共用 `ui/library/PlaylistDetailContent.kt`:沉浸头部(blur 封面垫底;收藏夹封面接口不回,用第一首 coverUrl 兜底;网格页点进来的封面由路由 `cover` query 兜底)+ 播放/下载/多选三胶囊 + 行尾 ⋯ 菜单(下一首播放/加入队列/下载/收藏/移出)+ 长按同款菜单 + 歌单内搜索 + 定位钮 + 补全进度行。本地歌单薄包装(loading/hasMore 恒 false),专属「从歌单移除」经 `removeSongLabel` 参数;合集条目无 owner,UP 名为空时副标题不渲染。
- 歌单内搜索:进入搜索态即 `loadAll()` 拉全量(978 首大合集必须全量才搜得到);点过滤子集播过滤子集——**用引用相等(`playing === state.songs`)区分普通列表与过滤列表,别按下标**(实测点第 3 首播出全量第 3 首的坑)。
- 定位钮:只在当前曲位于**已加载**曲目时出现并滚动(用 `animateScrollToItem`,LazyColumn 只组合可见项)。不实现"自动翻页找当前曲"——无法预知当前曲是否在后续分页,盲目翻完 978 首大合集仍找不到是糟糕体验;首页定位钮同理(榜内无当前曲不出现)。
- 曲目行当前曲:**播放中**显示音波条,**暂停中回退为播放三角**——只判 isCurrent 不看 isPlaying 会装成在播(踩过)。位置一律**叠在封面上**(见「播放与队列」去序号条)。

## 本地歌单与下载

- `LocalPlaylistStore` 纯 DataStore,不走 B 站接口,未登录可用;`LocalTrack` 存**完整快照含 aid**;歌单内按 bvid 去重。**不含手机本地音频文件**(那是「本地曲库」,未立项),存的是 B 站歌曲快照。
- 「存入本地歌单」**统一走 FavoritePickerDialog 双区**(上半 B 站收藏夹、下半本地歌单,勾选=存入/移出、就地新建)——独立的存歌单菜单项已删(与收藏重复,用户要求收敛)。
- 播放本地歌单 `playLocalPlaylist`:快照全量内存、无补全循环;**离线联动 = 按 bvid 查 `DownloadedStore` 元数据拿 fileName→`file://` 填 audioUrl**——⚠ 别用 fileOf 拼文件名(标题快照与下载时不一致)。
- 已下载:文件名 `<bvid>_<安全标题>.m4a`(防同名覆盖);`scanOrphans()` 开页双向同步(剪「有记录无文件」、补「有文件无记录」);下载页顶栏放大镜 = 本地过滤搜索(纯内存不走网络)。
- **离线封面**:下载完成把封面存 `files/covers/<bvid>.jpg`(≤4MB),`DownloadedTrack.coverUrl` 写本地 `file://`;旧记录/孤儿扫描经 `DownloadedStore.coverFor(track)` 本地优先回退远程。读取下载曲一律走 `coverFor`,删除下载时连封面一起删;否则断网/Coil 缓存淘汰后就是灰块。
- **下载队列(2026-11-15 补齐)= 并发可调 + 进度 + 暂停/续传 + 取消/重试**:并发上限在设置「下载并发」(1~3,默认串行;越高越容易撞 -412),`DownloadManager.pump()` 按上限拉起 job;进度按已收字节/Content-Length;暂停保留 `.part`(边下边写 `<bvid>_<标题>.m4a.part`),恢复按已有字节发 `Range` 续传——206 追加 / 200 清空重下 / 416 清掉重来一次,完成后改名成正式文件;**暂停/取消/失败三态由协程取消 + 任务表状态区分**(PAUSED 保 .part,取消删 .part,失败留 .part 可重试);队列状态全在内存,进程被杀后排队任务消失,残留 `.part` 在 DownloadManager 构造时清理(此时必无活任务)。
- 未做(等真需要):下载目录可选(需 SAF/content URI,整条存储链要改)、共享目录。

## 搜索页

- 联想 = `androidx.compose.ui.window.Popup` 浮层(独立窗口,不占布局不推走历史/结果,点外部自动关)——**别用 Column+zIndex**(浮层与 when 内容非同父时 zIndex 无效,平铺进 Column 又推走内容,两版都被否);**仅 Idle 态显示**(任何态显示会挂在结果页不消失);250ms 防抖 + mapLatest;阈值 ≥1 字。配方 docs §12。
- 搜索页热词 = **B 站音乐中心综合榜前 10 首歌名**(`rankingBlocking(1)` 的 `musicTitle`,与首页热歌榜同源),**别用全站热搜 `search/square`**(实测全是电竞/时政新闻,对音乐 App 零引导价值);`MainViewModel.ensureHotKeywords()` 首次进页拉一次(失败静默、下次重试),Idle 态在历史下方渲染「热门搜索」序号 chips,点词走 `searchFromHistory`(会进历史)。
- 头部计数「已加载 N / 共 N」诚实显示:⚠ B 站 `numResults` 封顶 1000,无真实总数,勿接。
- 搜索中 `Loading(previous)` 携带旧结果不闪白;首搜显示 `SkeletonList` 骨架(纯 alpha 呼吸,合规禁渐变)。
- 历史 chip 连点竞态:`searchGeneration` 代次守卫 + job 取消,旧响应后到被丢弃;清空历史 = 模态确认;键盘 imeAction=Search 直搜。
- **合集不可搜索**(`search_type=season/series` 全 -1200,docs §13b),别再探。
- 直达解析(`resolveDirect`)支持 BV/av 号与 **b23.tv 短链**(GET 跟 302 抠最终 URL 的 BV/av;⚠ 翻页/短链都别自增游标,见 docs)。解析失败静默降级普通搜索。
- 勿复活清单(用户明确撤掉):搜索筛选 chips、播放页常驻速度键(倍速走播放页「⋮ → 倍速播放」抽屉,与播放设置共用全局值)、首页标题行更新时间/播放全部钮、回顶部悬浮钮、首页五源切换入口、QueueContent 上下移重排按钮(参数保留无处显示)。
