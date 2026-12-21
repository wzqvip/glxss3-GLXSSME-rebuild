# 原厂「亮亮拍」：摄像头上眼镜、边看边录、FOV 三档

> 研究对象：原厂 2.3.7（`1_亮亮眼镜拍照.apk`，包名 `com.llvision.glass3.camera`）、
> 社区二合一 2.3.7（同一套 `.so`，dex 改过）、GLXSS ME 1.8.4。
> 反编译：`re/old-apks/photo-jadx`、`re/liangliang/jadx-out`；`.so`：`re/old-apks/photo-x/lib/arm64-v8a/`。
> 下文代码位置都以 photo-jadx 为准。

## 1. 结论先说

| 问题 | 原厂怎么做 | 和我们的差距 |
|---|---|---|
| 眼镜上显示什么 | **只投 HUD**（黑底 + 录像计时 + 分辨率 / FOV / 测光图标），**不投摄像头画面** | 我们新增了「摄像头画面投到眼镜」（GPU 读回 640×400） |
| 为什么录像流畅 | 解码、预览、编码全在 native + GPU：YV12 → `ANativeWindow`，GL 把同一帧分发到手机预览和 `MediaCodec` 输入 Surface，Java 层不碰像素 | 我们在 Kotlin 里逐像素 YUV→ARGB，再 `Bitmap` → 编码器；640×480 约 17–20 fps，1280×720 只有约 7 fps，CPU 占用约 70% |
| FOV 三档 | 流**不停**，按"请求帧率"重新 probe/commit；固件把几个特殊帧率当成 FOV 档位，输出分辨率不变 | 已加实验接口 `UvcCamera.setFov()`，还没在真机上验证 |

## 2. 眼镜上显示的内容：HUD，不是摄像头画面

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

整个布局里没有 `TextureView` 或 `SurfaceView`（二合一版也一样，只有手机端的
`fragment_camera_main.xml` 有），摄像头的 `addSurface()` 也只挂了手机预览
`mCameraView.getSurface()`。所以原厂在眼镜上看到的是**透视实景 + HUD**。
如果在原厂 App 里看到眼镜上有摄像头画面，需要确认是哪个 App、哪个模式，
目前反编译结果里找不到这条路径。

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
| 640×480 预览 + 录像 + 投眼镜 | 20.0 fps，0 丢帧 | 20 fps | 这档固件本身就是 20 fps |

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
