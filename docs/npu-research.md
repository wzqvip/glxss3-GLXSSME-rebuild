# Movidius 调用调研（2026-12-21）

> 问题：能不能让眼镜里的 Myriad 2（MA2450）替我们跑模型？
> 方法：网上找资料，加上对 1.7.4 / 1.9.1 解密固件和原厂 SDK 的静态分析。**没有刷写，也没有在眼镜上跑任何新代码。**
> 标记：【验】直接看到证据；【推】由证据推断；【未】没有验证。

## 1. 结论

1. **现有 G25 固件（1.7.4 / 1.9.1）没有可用的推理接口。**【验】USB 描述符只有接口 0–6，没有原厂人脸模块要用的接口 7。
2. **原厂确实做过在眼镜上跑的人脸模块。**【推】2.3.7 的 SDK 里留着整套命令，但配套固件不在我们手里。
3. **12 个 SHAVE 在现有固件里基本闲置。**【推】见 §3。
4. **给这颗芯片写自己的程序已经可行。**【验：他人公开结果】有人在同款 MA2450 上用自己的代码跑通了 YOLOX-Tiny（228 ms/帧）。没有人在这副眼镜上做过。【未】

## 2. 原厂人脸模块的协议（SDK 2.3.7）

来源：`com/llvision/usb/host/CommandCode.java`、`sdk/usb/a/a.java`（DataTransfer）、`libfacedtr-libusb.so`。

| 项 | 值 |
|---|---|
| USB 接口 | **7**（现有固件只有 0–6） |
| 发命令 / 读状态 | `bmRequestType` `0x21` / `0xA1`，`wValue=0`，`wIndex=7`，超时 500 ms |
| 数据 | bulk OUT 送图（SDK 按 1 MiB 分块），bulk IN 取结果 |

| bRequest | 名字 |
|---:|---|
| 1 | `SET_INIT_PARAMS_INFO` |
| 2 | `SET_FACE_NOTIFICATION_CALL_BACK` |
| 3 / 4 | `START_DETECT_FACE` / `STOP_DETECT_FACE` |
| 5 | `GET_FEATURE_FROM_PIC` |
| 6 | `SEND_TRACK_PHASE` |
| 7 | `SEND_IDENTIFIED_LEVEL` |
| 8 | `GET_FACE_MODULE_STATUS` |
| 9 | `SET_REDETECT_FACE` |

- 开始检测后，SDK 循环读 bulk IN，说明是**眼镜自己用摄像头检测，持续回传结果**。【推】
- 这是固定功能的人脸命令，没有看到“上传任意模型”的命令。【验】
- 参数和结果的结构不在 SDK 里，由调用它的第三方 App 定义。【推】
- 1.8.4 的 `CameraReportData`（人脸框 + 对焦状态）不能证明 SHAVE 在做检测。固件里有 `imx214M10MO` 字样，M10MO 是外置 ISP，人脸框更可能来自它。【推】

## 3. 固件里的 SHAVE

- `0x101485` 的 ELF **不是主固件**，而是一段 SHAVE 动态程序：段名 `.dyn.text`（2957 B，`0x1D000000`）和 `.dyn.data`（4 B，`0x1C000000`）。两版固件里逐字节相同。【验】
- 它的加载地址是 `0x821FA031`，找不到对这个地址的引用；12 个 SHAVE 的基址表（文件偏移 `0x11BE1C`）也没有引用；LEON 代码里没有直接访问 `0x20F00000` 起的 SHAVE 控制寄存器。【验】
- 所以这段程序应该只是被链接进来，没有运行。【推】静态分析可能漏掉间接访问，要在真机上读寄存器才能完全确认。【未】
- 相机走的是硬件 ISP（SIPP / CIF）寄存器，不占 SHAVE。【推】
- 镜像中间约 1 MB 的 `0xFF000000` 是加载到 `0x82100000` 的 640×400×4 开机黑屏图，不是填充。【验】

## 4. 网上找到的东西

| 内容 | 来源 | 价值 |
|---|---|---|
| `G26_PRO_RELEASE_10000051.img`（2,701,784 B） | [happyme531/glxss-client](https://github.com/happyme531/glxss-client) | 下一代机型的固件，大 1.2 MB，可能含推理部分。只适合拿来分析，**不能刷进 G25** |
| `G25_MainFW_1.9.2.decrypted.img`（1,525,136 B） | 同上 | 与 1.9.1 同大小、内容不同，来历未知 |
| `G25_MainFW_1.7.4.decrypted.img` | 同上 | git 哈希与我们自己解密的**完全一致** |
| `Force_security-offline_infrared_version.apk`（112.5 MB） | [ARClub 汇总页](http://arclub.cc/sys-nd/8.html) 的夸克网盘 | **最值得看**：名字像安防离线人脸版，可能带人脸固件、模型和接口 7 的参数格式 |
| `GLXSS ME（行业版）.apk`（6.9 MB）、`Glxss Live_v1.2.8(12).apk`（50.2 MB）及其修改版、投屏 zip（52.6 MB） | 同上 | 可能带其他版本的固件 |
| [LLvisionCompile](https://github.com/HowToLoveChina/LLvisionCompile) | 第三方上传，提交止于 2020-01 | 基于 OpenVINO 2019 R3 的模型转换工具（Laffe2）。只带 `ma2x8x`（Myriad X）运行时，**不对应本机的 MA2450** |
| [ZeroMips/aiy-myriad](https://github.com/ZeroMips/aiy-myriad) | MIT，2026-12 | 同款芯片：12 个 SHAVE、DDR、DMA、摄像头和 YOLOX-Tiny 都跑通，有详细寄存器笔记。经 SPI 启动 |
| [festeraeb/myriad-fw](https://github.com/festeraeb/myriad-fw) | Apache-2.0，2026-12 | 同款芯片，**经 USB 启动**自己的固件，带内存读写和代码加载。还没启用 SHAVE |

- 以上文件都还没有下载，“可能含”都是按名字和大小猜的。
- 原厂更新服务器 `update.llvision.com` 已不可用（HTTPS 握手失败，HTTP 返回 409）。
- 亮亮官网把 VPU 和 Laffe 引擎列为 GLXSS ME 的卖点，但没有找到公开的 SDK 或固件下载。

## 5. 可行路线

| 路线 | 能得到什么 | 难点 |
|---|---|---|
| **A. 找到人脸版固件** | 原厂的人脸检测 / 特征提取 | 取决于安防 APK 里有没有 G25 固件；功能固定，不能换模型 |
| **B. 只跑自己的程序** | 完整算力，可跑自选模型 | 显示、相机、声音全部没有，相当于一根计算棒 |
| **C. 给 1.9.1 加代码** | 保留显示和相机，再加推理 | 要在 LEON 里插入启动代码、找出空闲内存、加一条 USB 数据通道。工作量最大 |

建议顺序：先分析安防 APK 和 G26 固件（只读，没有硬件风险），再用路线 B 做最小启动测试，最后决定要不要做 C。

对 C 有利的条件：

- SHAVE 基本闲置；
- 主机可以直接发送明文镜像，AES 只在主机侧解密；目前没有见到设备校验签名的迹象【推】；
- 固件只进内存，断电就恢复到引导模式。但自写代码若误写外置存储仍有风险。

算力预期：228 ms/帧是 416×416 的 YOLOX-Tiny 在 600 MHz、11 个 SHAVE 下的成绩。眼镜的频率、散热和供电都不同，不能直接套用。

## 6. 未验证

- [ ] 安防 APK 是否带接口 7 的固件和模型。
- [ ] G26 固件是否有接口 7 或推理运行时。
- [ ] 1.9.2 与 1.9.1 的差异。
- [ ] 真机上 SHAVE 的时钟和运行状态。
- [ ] 本机 ROM 能否启动自写的最小程序。
