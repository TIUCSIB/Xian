# ROADMAP

> 只记**未完成**任务、技术债与想法;完成项移到 [CHANGELOG.md](CHANGELOG.md)。
> 功能规范见 [SPEC.md](SPEC.md),工程陷阱见 [PITFALLS.md](PITFALLS.md)。保持本文件短。

## 下一步(按推荐顺序)

1. **大会员账号实测音质升级**(需有大会员的账号):登录后 playurl 是否返回 30251/FLAC;选路代码已就位(§5)。2026-10-13 MuMu 已补测普通账号侧:四档弹窗选择 + pickStream 选路端到端 picked=30216/30232/30280、LOSSLESS 无 flac/dolby 落回 30280;只缺真实 VIP 验证
2. **下载目录可选**(默认应用私有;挪到共享 MUSIC 目录需 SAF/content URI,整条存储链要改)——下载队列/进度/暂停/续传/取消/并发已做(见 CHANGELOG)
3. **搜索建议**(s.search.bilibili.com/main/suggest 实测 code:3,需逆向签名参数,暂缓)
4. **播放页整体横屏布局**(MV 全屏横屏已做;播放页其它元素横屏未做)

## 技术债

- [ ] `FakeSongRepository` 仅测试链路;若 CI 化考虑加 fake 驱动 UI 测试
- [ ] 无应用图标自适应蒙版细节(目前音符前景 + 纯色底,够用)

## 长期想法(不承诺)

- 车机/Android Auto(Media3 天然支持,需 manifest 加 browsable 意图)
- 手机本地音频文件(「本地曲库」,未立项)
