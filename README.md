# TVCast — 安卓TV投屏接收端（无广告）

参考乐播投屏的核心能力，为安卓电视/盒子打造的 **DLNA 媒体渲染器（MediaRenderer）**。
手机与电视连同一 Wi-Fi 后，腾讯视频、爱奇艺、优酷、B 站等 App 点「TV」图标即可推送到电视播放。

## 下载

最新版本安装包见 [GitHub Releases](https://github.com/qqbn2020/dlna/releases/latest)（当前版本 `v1.0.0`）：

- **TV 端**：[app-debug.apk](https://github.com/qqbn2020/dlna/releases/latest/download/app-debug.apk)（约 7.9M）
- **手机端**：[phonecast-debug.apk](https://github.com/qqbn2020/dlna/releases/latest/download/phonecast-debug.apk)（约 810K）

## 环境要求

- minSdk 21（Android 5.0）｜ targetSdk 34
- 开发语言：**Kotlin**（`org.jetbrains.kotlin.android` 1.9.10，jvmTarget 1.8），源码位于各模块 `src/main/kotlin`（已由 Java 全量迁移，共 33 个业务类）
- 播放内核：Media3 ExoPlayer 1.1.1（mp4/mkv/webm/HLS m3u8 等）
- DLNA 协议栈：**零第三方依赖**，自研实现 SSDP + UPnP HTTP + SOAP + GENA
- 工程质量：`TvLog` 统一日志入口（`BuildConfig.DEBUG` 开关）、固定上限 daemon 线程池、JUnit 4.13.2 单元测试（纯协议逻辑）、lint 静态检查

## 构建

用 Android Studio 打开本项目目录即可（Gradle 8.4 wrapper / AGP 8.1.2）。
或命令行（需 Gradle ≥ 8.0 与 JDK 17+）：

```bash
gradle assembleDebug      # 构建两个模块的 Debug APK
gradle test               # 运行单元测试（Debug + Release 两个变体）
gradle lint               # 静态检查
```

产物：

- **TV 端**：`app/build/outputs/apk/debug/app-debug.apk`（装到电视，约 7.9M）
- **手机端**：`phonecast/build/outputs/apk/debug/phonecast-debug.apk`（装到手机，约 810K）

> 本机验证环境为 JDK 21（`jbr-21.0.11`）+ Gradle 8.7，需设置 `ANDROID_HOME`。Android Studio 自带的 Java 25 JBR 会让 Gradle 8.7 的 Groovy 报 `Unsupported class file major version 69`，请改用 JDK 21 或以下。

## 功能清单

| 模块 | 状态 | 说明 |
|------|------|------|
| SSDP 设备发现 | ✅ | M-SEARCH 应答 + 周期性 alive NOTIFY + byebye；应答复用发送 socket |
| 设备描述 / SCPD | ✅ | MediaRenderer:1，AVTransport / RenderingControl / ConnectionManager，输出 `<URLBase>` |
| SOAP 控制 | ✅ | SetAVTransportURI / **Play / Pause** / Stop / Seek / GetTransportInfo / GetPositionInfo / GetMediaInfo 等 |
| **暂停与恢复** | ✅ | Pause→PAUSED_PLAYBACK，Play→恢复；Stop 后 Play 用 lastUri 重载（保留字幕/画质/倍速/请求头）；状态经 GENA NOTIFY 实时回传手机端 |
| GENA 事件订阅 | ✅ | SUBSCRIBE/UNSUBSCRIBE、初始事件、SEQ 递增、超时刷新 |
| **GENA NOTIFY 送达** | ✅ | 原生 Socket 手写 NOTIFY（`HttpURLConnection` 方法白名单不含 NOTIFY），连续失败订阅自动剔除 |
| 音量控制 | ✅ | RenderingControl Get/SetVolume、Get/SetMute，静音状态实时读系统值 |
| 播放内核 | ✅ | ExoPlayer（独立 HandlerThread），HLS/mkv/mp4/webm，音频焦点 |
| **网页推屏（二维码直连）** | ✅ | TV 待机页显示二维码，手机浏览器扫码打开推屏页：粘贴链接播放 + 暂停/恢复/停止/音量/进度跳转（路由 `/push`、`/api/push`、`/api/control`、`/api/status`）；支持标题/UA/Referer 高级参数与状态、进度、订阅数回显（页面位于 `assets/push.html`） |
| **AirPlay 基础接收** | ⚠️ 实验性 | mDNS 广播 `_airplay._tcp` + HTTP:7000，支持 iPhone 视频推送（POST /play 解析二进制 plist、chunked 请求体）与 /rate 暂停恢复、/scrub 进度 |
| **手机镜像投屏** | ✅ | 配套手机端 App（`:phonecast` 模块）：MediaProjection 录屏 → H264 编码 → TCP 推流 → TV 端 MediaCodec 解码渲染，支持暂停/恢复/停止 |
| TV 界面 | ✅ | 待机页（设备名/IP/二维码/状态/服务与连接详情/开关，2s 刷新）、全屏播放页（停止按钮/返回提示）、镜像页（等比缩放/沉浸式/断开按钮）；遥控器焦点反馈、`values-sw720dp` 大屏适配、vector 应用图标与 TV banner |
| 手机端界面 | ✅ | 自动发现电视、按钮启用态（无会话时禁用控制按钮）、通知权限申请与结果处理、状态回显 |
| 前台服务保活 | ✅ | 通知栏实时显示"播放中/已暂停"，MulticastLock + WakeLock（带超时） |
| **图片推送** | ✅ | 识别 DLNA 图片元数据与图片扩展名 URL，全屏图片页显示（后台解码下采样、加载中/失败提示、任意键退出） |
| **开机自启** | ✅ | BOOT_COMPLETED 拉起服务；服务内轮询等待局域网 IP 就绪（最长 5 分钟）再启动广播 |
| **设备改名** | ✅ | 主界面点击设备名弹窗改名，自动重启服务刷新广播 |
| **悬浮窗权限引导** | ✅ | Android 10+ 后台弹界面受限，待机页检测并引导授权"显示在其他应用上层" |
| **网络变化自愈** | ✅ | NetworkCallback 监听 IP 变化，完整重建全部协议服务（含 Miracast/Cast）；线程池回收、端口就绪回调驱动待机页即时刷新；HTTP 端口从 49152 起逐个尝试绑定，避免探测/绑定竞态 |
| **Emby/Plex SOAP 兼容** | ✅ | SOAPACTION 缺失时从请求体解析并按动作推断服务、动作名大小写归一化、引号容错、命名空间前缀（`<u:CurrentURI>`）兼容 |
| **请求头透传（防盗链）** | ✅ | DefaultHttpDataSource：默认 UA + 跨协议重定向；网页推屏可传 ua/referer，按次覆盖不残留 |
| **倍速播放** | ✅ | 0.25x-4x，网页推屏按钮（API `action=speed`） |
| **画质选择** | ✅ | HLS/DASH 多码率限制 auto/1080/720/480（API `action=quality`） |
| **外挂字幕（网页推屏）** | ✅ | 推屏时附 srt/vtt 字幕地址即可加载（DLNA 协议本身不传字幕） |
| **系统音量映射** | ✅ | DLNA SetVolume/GetVolume 映射 STREAM_MUSIC，与电视遥控器音量互相同步 |
| **UDP 自动发现** | ✅ | TV 端 49411 应答 + 手机端配套 App"自动发现电视"按钮，免手输 IP |
| **AirPlay 屏幕镜像** | ⚠️ 实验性 | pair-setup/pair-verify（Curve25519+Ed25519，Tink）+ 镜像二进制流解析（SPS/PPS/未加密 NAL）→ MediaCodec 解码渲染；FairPlay 加密帧无法解密（新 iOS 可能中断），见"已知限制" |
| **Miracast WFD Sink** | ⚠️ 实验性（需 root） | RTSP M1-M7 信令（TCP 7236）+ RTP/MPEG2-TS 解复用 → H264 → MediaCodec；反射广播 WFD IE + P2P 组创建，**未 root/系统签名的设备源端发现不了本机**，协议栈仅 rooted ROM 或调试工具可触达 |
| **Google Cast 基础接收** | ⚠️ 实验性 | mDNS `_googlecast._tcp` + CASTV2 TLS(8009，BC 自签证书) + 心跳/连接/接收器/媒体消息（LOAD/PLAY/PAUSE/STOP/SEEK）；**官方发送端会做设备认证并断开**，仅实验性发送端可用 |

## 二期实现说明

### 网页推屏（二维码直连）
- TV 端 `UpnpHttpServer` 路由：`GET /push` 返回推屏网页（`assets/push.html`），`POST /api/push` 推送，`POST /api/control` 控制，`GET /api/status` 返回状态快照供页面轮询
- 二维码编码 `http://<TV-IP>:<port>/push`，由 ZXing 按视图实际像素生成；端口就绪由 `UpnpHttpServer.onPortChanged` 回调驱动刷新，替代固定延时猜测
- 适用于：路由器禁组播导致 DLNA 搜不到设备时的兜底方案

### AirPlay（实验性）
- `AirplayServer`：jmDNS 广播 + 自研 HTTP 处理（7000 端口，支持 chunked 请求体）
- `Bplist`：极简 bplist00 解析器，提取 `Content-Location`/`url`
- 屏幕镜像已实现实验性的 pair-setup/pair-verify 与未加密流解码，但 **FairPlay 加密帧无法解密**（需苹果 FP 算法，参考 UxPlay），新 iOS 大概率中断；iOS 17+ 部分视频推送场景也要求配对加密

### 手机镜像投屏（配套 App）
- TV 端：`MirrorServer`（TCP 49410）+ `MirrorDecoder`（H264 → Surface）+ `MirrorActivity`（等比缩放渲染）
- 手机端：`MirrorClient`（MediaProjection → MediaCodec 编码 → 推流）+ `ProjectionService`（前台服务）+ `MainActivity`
- 自定义推流协议：首行 `MIRROR {"w":..,"h":..}` 文本头 + 长度前缀帧（最高位=1 为 SPS/PPS 配置帧）+ JSON 命令帧（pause/resume/stop）
- 镜像暂停时 TV 端丢帧但保留最后画面；手机锁屏/投屏授权撤销自动断开

### 稳定性与代码质量要点
- **GENA NOTIFY**：`HttpURLConnection.setRequestMethod("NOTIFY")` 会抛 `ProtocolException` 且易被 `catch` 吞掉，现改为原生 Socket 手写 NOTIFY；连续失败 3 次的订阅自动剔除，SEQ 不再被失败次数污染
- **服务生命周期**：IP 变化时先完整关闭所有服务并置空引用再重建（Miracast/Cast 的 `shutdown()` 会终止内部线程池，不可复用旧实例）；线程池设上限并在 shutdown 回收
- **HTTP 服务器**：固定 32 线程池、chunked 解码、头结束判定修正、Regex 预编译缓存
- **日志与弃用 API**：两模块 `TvLog`（release 不输出 URL/请求头）；弃用 API 按 SDK 分支替换
- **minSdk 21 兼容**：注意 Kotlin 的 `getOrPut`/`getOrDefault` 会生成 `HashMap.getOrDefault`（API 24+），已改为显式缓存写法

## 暂停/恢复实现链路（重点）

1. 手机端发送 SOAP `Pause` → `SoapActionHandler` → `PlayerManager.pause()` → `PAUSED_PLAYBACK`
2. `PlayerManager.setTransport()`（状态去重）→ `EventSubscribers.notifyTransportState()` → 原生 Socket 发 GENA NOTIFY 给所有订阅者
3. 手机端 UI 状态同步；再发 `Play` → `play()`：若暂停直接 `setPlayWhenReady(true)` 恢复
4. 兼容"Stop 后 Play"的发送端：`stopByRemote()` 保留 `lastUri`，`play()` 自动重新加载

## 验证状态

截至当前版本，本机执行 `gradle assembleDebug test lint`：

- **BUILD SUCCESSFUL**，Kotlin 编译警告 0，lint Error 0
- 8 个单元测试在 Debug / Release 两个变体全部通过（`UpnpXmlTest`、`ProtocolUtilTest`，覆盖 XML 转义、时间格式化、动作名归一化等纯协议逻辑）
- 剩余 19 条 lint Warning 为可接受项（Media3 1.1.1 有新版、实验性 Cast 信任所有证书、TV banner 尺寸、硬件 ID 生成 UDN）
- 已确认 `assets/push.html`、vector 图标与 TV banner 打包进 APK

## 已知限制（后续版本计划）

- 暂不支持 flv/rtmp（ExoPlayer 不支持，可换 ijkplayer）
- 列表播放（Next/Previous）为占位实现
- AirPlay 屏幕镜像为实验性：已实现 pair-setup/pair-verify 配对与未加密镜像流解码；**FairPlay 加密帧无法解密**（需苹果 FP 算法，参考 UxPlay），iOS 10+ 的镜像大概率因此中断，旧 iOS 或未加密镜像源可验证
- Miracast WFD Sink 为实验性：完整 RTSP/RTP/TS/H264 协议栈已实现，但**广播 WFD IE 需 root/系统签名**，普通 ROM 上源端无法发现本机（代码保留，供 rooted ROM / 调试工具直连验证）
- Google Cast 为实验性：协议栈完整（mDNS/CASTV2/TLS/媒体控制），但**官方发送端执行设备认证（factory key 签名）会拒绝非认证设备**，仅实验性发送端可互联
- AirPlay/网页推屏/镜像/Cast 协议均未做鉴权，仅限家庭内网使用；`/api/*` 无 CSRF 防护
- 依赖版本仍为 AGP 8.1.2 / Kotlin 1.9.10 / Media3 1.1.1，升级需同步验证 Media3 API 与 Gradle 缓存
- release 未启用混淆与签名配置；`usesCleartextTraffic="true"` 全局放开；端口散落在各服务常量中，未统一集中管理

## 测试建议

1. 电视安装 APK，打开 App（自动启动投屏服务），记录界面上的 IP
2. 手机与电视连同一 Wi-Fi，打开腾讯视频/B站 → 播放页点 TV 图标 → 选中 "TVCast-xxx"
3. 验证：播放、暂停、恢复、拖进度条、调音量、退出后重连
4. 若搜不到设备：用手机浏览器扫 TV 待机页二维码走网页推屏（可试 UA/Referer 高级参数、进度跳转与状态回显）；或检查路由器 AP 隔离/组播过滤
5. 镜像：手机装 phonecast APK → 授权通知与录屏权限 → 输入 TV IP 或"自动发现电视" → 开始投屏 → 验证画面延迟、暂停/恢复、TV 端断开按钮
6. AirPlay：iPhone 控制中心"屏幕镜像"可见设备（镜像中断属预期），Safari/相册中尝试隔空播放视频推送
7. 网络自愈：播放中切换 Wi-Fi 或开关路由器，观察待机页服务状态、二维码与订阅数是否自动恢复
