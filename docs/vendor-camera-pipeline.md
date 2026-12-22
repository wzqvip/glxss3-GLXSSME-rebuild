# 原厂「亮亮拍」：摄像头上眼镜、边看边录、FOV 三档

> 研究对象：原厂 2.3.7（`1_亮亮眼镜拍照.apk`，包名 `com.llvision.glass3.camera`）、
> 社区二合一 2.3.7（同一套 `.so`，dex 改过）、GLXSS ME 1.8.4。
> 反编译：`re/old-apks/photo-jadx`、`re/liangliang/jadx-out`；`.so`：`re/old-apks/photo-x/lib/arm64-v8a/`。
> 下文代码位置都以 photo-jadx 为准。

## 1. 结论先说

| 问题 | 原厂怎么做 | 和我们的差距 |
|---|---|---|
| 眼镜上显示什么 | **摄像头画面 + HUD**。画面由眼镜固件直接上屏，手机只发 HUD 叠加层（§2） | 已照做（2026-12-21），不经过手机 |
| 为什么录像流畅 | 解码、预览、编码全在 native + GPU：YV12 → `ANativeWindow`，GL 把同一帧分发到手机预览和 `MediaCodec` 输入 Surface，Java 层不碰像素 | 已改成 GPU 管线（§3），720p 预览 + 录像 30 fps |
| FOV 三档 | 流**不停**，按"请求帧率"重新 probe/commit；固件把几个特殊帧率当成 FOV 档位，输出分辨率不变 | 已实现，真机验证（§4） |

和原厂逐项对照见 [§6](#6-和原厂对照2026-12-21)。

## 2. 眼镜上显示的内容：固件直显摄像头 + 手机发的 HUD 叠加层

> 更正（2026-12-21）：之前写「原厂只投 HUD，不投摄像头画面」，是错的。App 里确实找不到投画面的代码，
> 因为画面**根本不经过手机**，是固件在眼镜里直接送上屏的。

### 2.1 显示模式的真实含义（`0xA1/0x05`）

| 模式 | 视频层（摄像头） | 图形层（手机发的 RGBA） | 原厂用在哪 |
|---|---|---|---|
| 1 | 固件把摄像头帧直接送屏 | 颜色 = `#010101` 的像素透明，其余不透明 | `startCaptureScreen(1)`：HUD（代码里叫 `mOverlayScreen`） |
| 2 | 不送 | 整层不透明 | `startCaptureScreen(0)`：镜像手机屏幕 |

固件证据（1.9.1 解密镜像，SPARC 小端；VA = 文件偏移 + `0x7ff32af0`，低端数据段 + `0x81f12378`）：

- `0x80042700` 是 LCD 消息处理：模式存到 `0x82019344`，1 → `0x800490b0`，2 → `0x80049080`。
- `0x800490b0`：图形层配置寄存器（+0x400）`|= 0x120`，再把透明色设成 `0x010101`；`0x80049080` 清掉这两位。
- `0x80042934`：每个摄像头帧到来时，**只有模式 == 1** 才放进 LCD 的视频层队列。
- `0x800427b0`：初始化两层，图形层 640×400 / 行宽 2560（RGBA），视频层 640×400 / 行宽 640（YUV）。
- 原厂 HUD 布局 `activity_extend_screen.xml` 的背景正好是 `#010101`。

### 2.2 我们的实现

`CameraHudOut`：显示模式 1，叠加层底色 `#010101`。「取景 HUD」在上面画信息，「摄像头画面」发一张全透明层。
省掉的旧路径：摄像头帧 USB 上行 → GL → 读回 → 1 MB USB 下行（实测单这一步约 48 ms，还限 15 fps）。

- 开摄像头的 vendor 前置命令本来就会切到模式 1，所以「眼镜显示：关」要主动发黑帧并切到模式 2。
- 180° 软件翻转翻不了固件那层：此时画面退回手机中转（`CameraLcdOut`），HUD 只有信息。

### 2.3 原厂 App 侧怎么发 HUD

`CameraFragment.openExendScreen()`：

1. 把 `layout/activity_extend_screen.xml` inflate 进一个 `WIDTH × 480` 的 `RelativeLayout`
   （背景 `#010101`，内容是 `extend_recordTime`、`extend_resolution_*`、`extend_fov`、
   `extend_auto_exposure`、`extend_location`、`extend_face`）；
2. 调用 `mLcdClient.createCaptureScreen(activity, rlExtendRootView, listener)`。

`LCDClient$GlxssWidgetHelper`（`framework/lcd/LCDClient.java` 245–360 行）：

```
prepareCaptureWidget(cb)               → LCDService 给回一个 Surface
DisplayUtils.getVirtualDisplay(surface) → 用这个 Surface 建 VirtualDisplay
DisplayUtils.createPresentation(view)   → 把 HUD View 放进 Presentation 显示到 VirtualDisplay 上
startCaptureScreen(1)                   → LCDService 读 VirtualDisplay 的帧，推给眼镜 LCD
```

整个布局里没有 `TextureView` 或 `SurfaceView`，摄像头的 `addSurface()` 也只挂了手机预览，
与「画面由固件直显」一致。

## 3. 为什么原厂边录边预览不卡

`sdk/camera/UVCCamera.java` + `libUVCCamera.so`（serenegiant UVCCamera 改版）：

- **native 取流 + 转换**：`libuvc` 收帧 → `uvc_YV12ToNV21` 等 NEON 转换（`libyuvto.so` 是 libyuv）→
  `ANativeWindow_lock / unlockAndPost` 直接写进预览 Surface（`nativeSetPreviewDisplay`）。
- **一帧多路**：`UVCCameraHandlerMultiSurface` 用 GL `RendererHolder` 把同一张纹理画到多个 Surface：
  `addSurface(surface, isRecordable)`。手机预览是一路，录像时 `MediaSurfaceEncoder` 的
  `createInputSurface()` 是另一路，编码器直接吃 GPU 纹理，没有 CPU 拷贝。
- 另有 `nativeSetCaptureDisplay`（拍照/回调用的 capture Surface）和 `encoder2/HWConsumer`、
  `EasyMuxer`（推流路径）。
- 录像码率 `setRecordBitRate(mVR * 1024 * 1024)`，按段录（`RecordStatusListener`）。

对照我们：`UvcCamera` 读线程里 Kotlin 逐像素转 ARGB → `Bitmap` →
`VideoRecorder` 再把 `Bitmap` 喂给编码器。实测（LG G850N）：

| 档位 | 我们的帧率 | 备注 |
|---|---|---|
| YV12 640×480 | 17–20 fps（同时手机投屏 10 fps） | 原厂标称 30 |
| YV12 1280×720 | 约 7 fps，App CPU 约 70% | 帧大小 1382400 B，组帧正常，纯 CPU 瓶颈 |

改成 GPU 管线 + 异步多 URB 读之后（2026-12-21，同一台手机）：

| 场景 | 摄像头 / 录像 | 眼镜 | 备注 |
|---|---|---|---|
| 720p 只预览 | 24.9 fps（切 FOV 后 29.3） | — | GL 每帧 2–4 ms，0 丢帧 |
| 720p 预览 + 录像 + 投眼镜 | 23.0 fps，0 丢帧，8.8 Mbps，硬件编码 `c2.qti.avc.encoder` | ~12 fps | 眼镜在 ≥720p 时限 15 fps 让出 USB 带宽 |
| 720p 同上，眼镜不限速 | 18.5 fps | ~18 fps | 720p 35 MB/s + LCD 19 MB/s，USB 2.0 bulk 吃满 |
| 640×480 预览 + 录像 + 投眼镜 | 20.0 fps，0 丢帧 | 20 fps | 当时的旧数据；640×480 只预览后来实测 30 fps，并不是固件只有 20 |
| 720p 预览 + 录像 + 眼镜 HUD | **30.0 fps，0 丢帧**（22 s / 663 帧，期间拍 3 张照） | HUD 有变化才重画 | 和原厂同一用法 |
| 720p 预览 + 录像 + 投眼镜，60 s | 22.9 fps，0 丢帧 | 限 15 fps | 旧做法：画面经手机中转，USB 2.0 带宽所限 |
| 720p 预览 + 录像 + **眼镜内直显** | **30.1 fps，0 丢帧**（22 s / 670 帧） | 固件自己刷新 | 现在的做法（§2） |

**已实现（2026-12-21）**，见 [ch-app.md §2.1.2](ch-app.md)。原方案：**YV12 三个平面直接当 GL 纹理上传，片元着色器做 BT.601 full range 转 RGB**，
再用 EGL 把同一帧画到 ① 手机预览 Surface ② `MediaCodec` 输入 Surface ③（可选）一个 640×400 的
`ImageReader`，给眼镜 LCD 用。这样转换和缩放都在 GPU 上，CPU 只剩 USB 收包。

## 4. FOV 三档

### 4.1 App 层

- `CameraFragment`：只在录像模式下，Fn 单击或点图标时循环 `mFov = (mFov + 1) % 3`，
  图标 `btn_fov_10x2x / 15x2x / 20x2x`（1.0× / 1.5× / 2.0×），500 ms 后 handler 消息 93 →
  `mCameraClient.setFov(mFov)`（防抖）。
- 一路 AIDL 到 `UVCCamera.setFov(int)` → `nativeSetFov(ptr, level)`。

### 4.2 native：`libUVCCamera.so` 0xdb38（arm64）

用字符串 `set fov prop query error` 反查到函数，反汇编（capstone）逻辑如下：

```c
int UVCCamera::setFov(int level) {
    // this->width @+0x14, height @+0x18, frameFormat @+0x1c, curFps @+0x24
    if (width == 1280 && height == 720) {
        if (curFps == 30) {               // 正常 30 fps 档
            if (level >= 4) return -2;
            fps = {30, 25, 26, 28}[level]; // 表在 .rodata 0x174b0
        } else if (curFps == 22) {
            if (level >= 3) return -2;
            fps = 22 - level;              // 22 / 21 / 20
        } else return -2;
    } else if (width == 1920 && height == 1080) {
        if (level > 2 || curFps != 23) return -2;
        fps = {23, 25, 24}[level];         // 表在 0x17aac
    } else return -2;                      // 640×480 等其它档位：不支持

    fmt = (frameFormat == 0) ? 3 : 10;
    ret = uvc_get_stream_ctrl_format_size_fps(devh, &ctrl, fmt, width, height, fps, fps);
    if (ret) { LOGE("set fov prop query error. ret = %d", ret); return ret; }
    return uvc_stream_ctrl(strmh, &ctrl);   // 在运行中的流上重新 probe + commit
}
```

要点：

1. **FOV 是用"请求帧率"编码的**：固件把 1280×720 下的 25/26/28 fps、1080p 下的 25/24 fps
   当作视场档位，输出尺寸不变，应该是传感器侧裁切（ISP 数字变焦）。
2. **只有 1280×720 和 1920×1080 支持**；原厂 640×480 直接返回 -2。
3. **不停流**：`uvc_stream_ctrl` 只发 `SET_CUR(probe)` + `SET_CUR(commit)`，不切 alt、不重开 bulk。

> 更正：之前 `re/liangliang/fov_capture.txt` 里看到的 `bFrameIndex 3↔4` 交替，
> 是打开流时原厂固定的"先 probe 3 号帧热身、再落到 4 号帧"的序列（我们 `probeAndCommit` 照抄了），
> 不是 FOV 切换。那次抓包是 640×480，原厂 setFov 在这个分辨率下根本不会发请求。

### 4.3 我们的实验实现

`UvcCamera.setFov(level)`：

- 只在 1280×720 / 1920×1080 下工作，帧率表同上（不判断当前帧率）；
- `GET_CUR(probe)` → 改 `bFormatIndex / bFrameIndex / dwFrameInterval = 1e7 / fps` →
  `SET_CUR(probe)` → `GET_CUR(probe)` 读回 → 原样 `SET_CUR(commit)`，不停读线程；
- oplog：`UVC setFov level=… fps=… interval=… probe=… back=…(interval=…) commit=…`；
- `select()` 现在会把每个帧描述符的帧率列表打进 oplog：
  `UVC selected YV12 1280x720 frameIdx=… intervals=30.0,25.0,…`。
  如果 720p 的描述符里确实列了 25/26/28，就说明这条路对。

调试命令（先在 App 里把摄像头切到 1280×720 并打开）：

```sh
adb shell "su -c 'am broadcast -n com.wzqvip.glxsscast/.diag.DebugReceiver --es cmd uvc_fov --ei level 1'"
```

### 4.4 待验证

- [x] 720p 描述符的 interval 列表里有没有 25/26/28：有，完整列表 `60,58,56,55,30,28,26,25,24,23,22,21,20`。
- [x] 运行中 re-commit 后画面是否真的放大：是，1.5× / 2.0× 逐级放大中心区域；不用停流，不用清 halt，
  帧头同步不受影响（LG G850N 实测，拍照对比）。精确倍率还没用标定图量过。
- [ ] 如果固件不接受运行中 commit，退一步用 `restartStream()`（停流 → probe 新帧率 → 重启），代价是约 1 s 黑帧。
- [ ] 640×480 下能否用同样的帧率技巧（原厂不支持，可能固件也不支持）。

## 5. 拍照、换档和卡死（2026-12-21 真机实验）

### 5.1 组帧：短包结束一帧

固件每帧以一个短 USB 包结尾（libuvc 也是一个 transfer 收一帧）。换档后头 1–2 帧仍是**旧尺寸**，
按字节数定长切帧会把旧帧拼进新画面（早期的「800 万照片」其实是几张 720p 拼的）。
`FrameAssembler` 按短包切帧，长度不对的整帧丢弃，oplog 记 `first frame after … dropped=N stale`。

### 5.2 大尺寸档位的描述符是短的

1280×960、4128×3104、3264×2448 的帧描述符少了 4 字节 `dwMaxVideoFrameBufferSize`
（`bLength = 22 + 4n`，标准是 `26 + 4n`）。按标准布局解析会得到 0.04 fps；真实值是 30 / 10 / 10 fps。
见 `FrameDescriptor`。

### 5.3 换档规则

XU `0x21/0x01 wValue=0x0d0d wIndex=0x0400` 是摄像头开（1）/关（0）。

| 操作 | 结果 |
|---|---|
| 720p → 1080p，不断电直接 commit | 约 1 s 旧帧后没数据，媒体流水线卡死 |
| 720p / 640×480 / 1280×960 互切，先关 100 ms 再开、等 1 s | 正常，首帧约 0.8 s |
| 640×480 → 3264×2448 / 4128×3104，**不断电**直接切 | 正常 |
| 640×480 / 1280×960 → 3264×2448，断电重开 | 一帧都没有，下次换档时才吐出来 |
| 刚灌完固件（摄像头没在出流）就关/开一次 | 只出 1 帧就卡死 |
| 停止读取但不发「关」（App 出流中途被杀） | 时好时坏：隔 11 s、31 s 重开正常过，也有一次隔 16 s 重开就没数据，要「复位眼镜」 |
| 1920×1080@30、1280×960@30 | 出几秒后卡死（62 / 55 MB/s，超过 USB 2.0） |
| 1920×1080@23（原厂 native 用的帧率） | 不卡，但只有约 7 fps |

**通电到 commit 要快** 【验】：`0x0d0d`=1 之后约 60 ms 内必须 commit，否则只出一帧就没数据。14 次打开里，间隔
≤ 54 ms 全部正常，63–77 ms 全部失败；摄像头本来就通着电时不受影响。以前在两者之间插了一帧屏幕画面（1 MB），
App 刚启动时要 50 ms 以上，所以「重启 App 后第一次开摄像头没画面，再开一次就好」。现在先恢复画面再通电，间隔
13–16 ms。换档时通电后等 1 s 再 commit 也正常，60 ms 到 1 s 之间没有逐点测。上表里「刚灌完固件」「中途被杀」两行
可能也是这个原因【推】。

所以 App 只列 1280×720 和 640×480。「正在出流的尺寸」属于设备而不是 App，存在
`SharedPreferences`（键含开机次数和 `/dev` 路径），App 被杀后重开也能选对规则。

### 5.4 高清拍照

原厂 `takePicture`：4:3 预览下切到 3264×2448@10，取一帧，再切回；**16:9 预览时原厂不拍 800 万**，
直接存当前尺寸的帧。

我们：当前档 → 640×480 → 3264×2448（或 4128×3104）→ 取第 1 帧 → 切回原档和视场。
换尺寸断电重开后的等待从原厂的 1 s 缩到 500 ms（300 ms 正常，150 ms 没数据，还可能要复位才恢复）【验】。
取到照片从 3.6 s 降到 2.5 s，整个过程从 6.3 s 降到 4.7 s（800 万，华为实测）；存盘和恢复预览同时进行。
预览停约 6 s（1300 万约 7 s）；800 万连拍 5 次全部成功。录像中拍照只存预览尺寸，不打断录像。

拍照后自动曝光会停在拍照状态：暗处拉长曝光，720p 从 30 掉到 16.6 fps（画面更亮），光线好时看不出来。
切回后先 commit 一个不同的帧率、隔 0.5 s 再切回目标档就恢复；只 commit 同一个帧率没有用。
见 `UvcCamera.backToVideoExposure()`。

### 5.5 测光 / 防频闪

- 测光：`0x21/0x01 wValue=0x0303 wIndex=0x0400 len=10`，5 个 u16 LE：模式（0 平均 / 1 中央 / 2 点）、
  左、上、右、下（默认 50,50,100,100）。
- 防频闪：`wValue=0x0808 len=1`：1 = 50 Hz，2 = 60 Hz，4 = 关。
- 设备接受了命令；**画面上的实际效果还没对比验证**。GET_CUR 读回的内容没有意义。

### 5.6 卡死后软件复位

`0xA1/0x18` 能让眼镜重启回 `03E7:2150`，App 自动重灌固件并重连，约 5 s，不用拔线。
页面按钮「复位眼镜」。

## 6. 和原厂对照（2026-12-21）

| 功能 | 原厂 | 我们 |
|---|---|---|
| 720p 预览 + 录像 | 标称 30 fps | 30.0 fps，0 丢帧 |
| 录像码率 / 分段 | 13 Mbps，30 分钟一段 | 同（实际码率随画面，约 8–10 Mbps）；分段逻辑未实测 |
| 空间 < 500 MB、电量 ≤ 5% 自动停 | 有 | 有，未实测 |
| FOV 1.0 / 1.5 / 2.0× | Fn 单击循环 | 同（需把 Fn 单击绑定成「切视场」）；录像中切换不断 |
| 眼镜 HUD | 摄像头画面上叠分辨率、FOV、测光、计时 | 同；没有定位、人脸图标 |
| 800 万照片 | 仅 4:3 预览时 | 任何预览档都可以，另有 1300 万；停约 6–7 s |
| 测光 / 防频闪 | 有 | 有，效果未对比 |
| 眼镜上的摄像头画面 | 固件直显（显示模式 1） | 同；另外可以只看画面、不要 HUD |
| 推流、人脸、定位水印 | 有 | 没做 |
