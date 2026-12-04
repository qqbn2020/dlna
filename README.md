# TVCast — 安卓TV投屏接收端（无广告）

参考乐播投屏的核心能力，为安卓电视/盒子打造的 **DLNA 媒体渲染器（MediaRenderer）**。
手机与电视连同一 Wi-Fi 后，腾讯视频、爱奇艺、优酷、B 站等 App 点「TV」图标即可推送到电视播放。

## 环境要求

- minSdk 21（Android 5.0）｜ targetSdk 34
- 播放内核：Media3 ExoPlayer 1.1.1（mp4/mkv/webm/HLS m3u8 等）
- DLNA 协议栈：**零第三方依赖**，自研实现 SSDP + UPnP HTTP + SOAP + GENA

## 构建

用 Android Studio 打开本项目目录即可（Gradle 8.4 / AGP 8.1.2，Studio 会自动配置 wrapper）。
或命令行（需本机安装 Gradle ≥ 8.0）：

```bash
gradle assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## 功能清单

| 模块 | 状态 | 说明 |
|------|------|------|
| SSDP 设备发现 | ✅ | M-SEARCH 应答 + 周期性 alive NOTIFY + byebye |
| 设备描述 / SCPD | ✅ | MediaRenderer:1，AVTransport / RenderingControl / ConnectionManager |
| SOAP 控制 | ✅ | SetAVTransportURI / **Play / Pause** / Stop / Seek / GetTransportInfo / GetPositionInfo / GetMediaInfo 等 |
| **暂停与恢复** | ✅ | Pause→PAUSED_PLAYBACK，Play→恢复；Stop 后 Play 自动用 lastUri 重载播放；状态经 GENA NOTIFY 实时回传手机端 |
| GENA 事件订阅 | ✅ | SUBSCRIBE/UNSUBSCRIBE、初始事件、SEQ 递增、超时刷新 |
| 音量控制 | ✅ | RenderingControl Get/SetVolume、Get/SetMute |
| 播放内核 | ✅ | ExoPlayer（独立 HandlerThread），HLS/mkv/mp4/webm，音频焦点 |
| **网页推屏（二维码直连）** | ✅ | TV 待机页显示二维码，手机浏览器扫码打开网页推屏：粘贴链接播放 + 暂停/恢复/停止/音量（路由 `/push`、`/api/push`、`/api/control`） |
| **AirPlay 基础接收** | ⚠️ 实验性 | mDNS 广播 `_airplay._tcp` + HTTP:7000，支持 iPhone 视频推送（POST /play 解析二进制 plist）与 /rate 暂停恢复、/scrub 进度；**不含 iOS 屏幕镜像**（需 pair-verify 加密握手） |
| **手机镜像投屏** | ✅ | 配套手机端 App（`:phonecast` 模块）：MediaProjection 录屏 → H264 编码 → TCP 推流 → TV 端 MediaCodec 解码渲染，支持暂停/恢复/停止 |
| TV 界面 | ✅ | 待机页（设备名/IP/二维码/状态/服务开关）、全屏播放页、镜像页（等比缩放/沉浸式/断开按钮） |
| 前台服务保活 | ✅ | 通知栏实时显示"播放中/已暂停"，MulticastLock + WakeLock |
| **图片推送** | ✅ | 识别 DLNA image/* 元数据与图片扩展名 URL，全屏图片页显示（后台解码下采样） |
| **开机自启** | ✅ | BOOT_COMPLETED 拉起服务；服务内轮询等待局域网 IP 就绪（最长 5 分钟）再启动广播 |
| **设备改名** | ✅ | 主界面点击设备名弹窗改名，自动重启服务刷新广播 |
| **悬浮窗权限引导** | ✅ | Android 10+ 后台弹界面受限，待机页检测并引导授权"显示在其他应用上层" |
| **网络变化自动重启** | ✅ | NetworkCallback 监听 IP 变化，自动重建 SSDP/HTTP/AirPlay/发现服务并重新广播 |
| **Emby/Plex SOAP 兼容** | ✅ | SOAPACTION 缺失时从请求体解析、动作名大小写归一化、引号容错 |
| **请求头透传（防盗链）** | ✅ | DefaultHttpDataSource：默认 UA + 跨协议重定向；网页推屏可传 ua/referer |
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
- TV 端 `UpnpHttpServer` 新增路由：`GET /push` 返回推屏网页，`POST /api/push` 推送视频，`POST /api/control` 控制播放
- 二维码编码 `http://<TV-IP>:<port>/push`，由 ZXing 生成显示在待机页
- 适用于：路由器禁组播导致 DLNA 搜不到设备时的兜底方案

### AirPlay（实验性）
- `AirplayServer`：jmDNS 广播 + 自研 HTTP 处理（7000 端口）
- `Bplist`：极简 bplist00 解析器，提取 `Content-Location`/`url`
- 局限：iOS 17+ 设备部分场景要求配对加密，视频推送可能被拒；iOS 镜像未实现（需 Curve25519/Ed25519 pair-verify，可参考 UxPlay 移植）

### 手机镜像投屏（配套 App）
- TV 端：`MirrorServer`（TCP 49410）+ `MirrorDecoder`（H264 → Surface）+ `MirrorActivity`（等比缩放渲染）
- 手机端：`MirrorClient`（MediaProjection → MediaCodec 编码 → 推流）+ `ProjectionService`（前台服务）+ `MainActivity`
- 自定义推流协议：首行 `MIRROR {"w":..,"h":..}` 文本头 + 长度前缀帧（最高位=1 为 SPS/PPS 配置帧）+ JSON 命令帧（pause/resume/stop）
- 镜像暂停时 TV 端丢帧但保留最后画面；手机锁屏/投屏授权撤销自动断开

## 构建

- **TV 端 APK**：`gradle :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`（装到电视）
- **手机端 APK**：`gradle :phonecast:assembleDebug` → `phonecast/build/outputs/apk/debug/phonecast-debug.apk`（装到手机）

## 暂停/恢复实现链路（重点）

1. 手机端发送 SOAP `Pause` → `SoapActionHandler` → `PlayerManager.pause()` → `PAUSED_PLAYBACK`
2. `PlayerManager.setTransport()` → `EventSubscribers.notifyTransportState()` → GENA NOTIFY 推给所有订阅者
3. 手机端 UI 状态同步；再发 `Play` → `play()`：若暂停直接 `setPlayWhenReady(true)` 恢复
4. 兼容"Stop 后 Play"的发送端：`stopByRemote()` 保留 `lastUri`，`play()` 自动重新加载

## 已知限制（后续版本计划）

- 暂不支持 flv/rtmp（ExoPlayer 不支持，可换 ijkplayer）
- 列表播放（Next/Previous）为占位实现
- AirPlay 屏幕镜像为实验性：已实现 pair-setup/pair-verify 配对与未加密镜像流解码；**FairPlay 加密帧无法解密**（需苹果 FP 算法，参考 UxPlay），iOS 10+ 的镜像大概率因此中断，旧 iOS 或未加密镜像源可验证
- Miracast WFD Sink 为实验性：完整 RTSP/RTP/TS/H264 协议栈已实现，但**广播 WFD IE 需 root/系统签名**，普通 ROM 上源端无法发现本机（代码保留，供 rooted ROM / 调试工具直连验证）
- Google Cast 为实验性：协议栈完整（mDNS/CASTV2/TLS/媒体控制），但**官方发送端执行设备认证（factory key 签名）会拒绝非认证设备**，仅实验性发送端可互联
- AirPlay/网页推屏/镜像/Cast 协议均未做鉴权，仅限家庭内网使用

## 测试建议

1. 电视安装 APK，打开 App（自动启动投屏服务），记录界面上的 IP
2. 手机与电视连同一 Wi-Fi，打开腾讯视频/B站 → 播放页点 TV 图标 → 选中 "TVCast-xxx"
3. 验证：播放、暂停、恢复、拖进度条、调音量、退出后重连
4. 若搜不到设备：用手机浏览器扫 TV 待机页二维码走网页推屏；或检查路由器 AP 隔离/组播过滤
5. 镜像：手机装 phonecast APK → 输入 TV IP → 开始投屏 → 验证画面延迟、暂停/恢复、TV 端断开按钮
6. AirPlay：iPhone 控制中心"屏幕镜像"可见设备（镜像不可用属预期），Safari/相册中尝试隔空播放视频推送
