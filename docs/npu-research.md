# Movidius 调用调研（2026-12-21）

> 问题：能不能让眼镜里的 Myriad 2（MA2450）替我们跑模型？
> 方法：网上找资料，加上对解密固件、原厂 SDK 和安防 APK 的静态分析。**没有刷写，也没有在眼镜上跑任何新代码。**
> 标记：【验】直接看到证据；【推】由证据推断；【未】没有验证。

## 1. 结论

1. **能调用的可能性很大，途径是换用原厂的 G26 固件。**【推】G26 固件是一台通用推理服务器：主机上传模型，眼镜用摄像头或主机送来的画面推理，再回传结果。
2. **原厂 SDK 4.8 把 G25 和 G26 归为同一份固件。**【验】配置文件写着 `#G25/G26 → G26_PRO_RELEASE_10000053.img`；代码见到 `03E7:2150` 就加载它，不区分型号。
3. **还不知道我们这副 GLXSS ME 能不能用它。**【未】SDK 里有 G25A、G25B 两种硬件，本机属于哪种没有确认，也没有试过启动。
4. **现用的 G25 固件（1.7.4 / 1.9.1 / 1.9.2）没有推理接口。**【验】USB 描述符只有接口 0–6，12 个 SHAVE 基本闲置（见 §3）。
5. **退路是自己写程序。** 有人在同款 MA2450 上跑通了 YOLOX-Tiny（228 ms/帧）；没有找到在这副眼镜上做过的公开记录。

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

## 4. G26 固件：现成的推理服务器

来源：安防 APK（`Force_security-offline_infrared_version.apk`）、`platform-4.8.0.4-release.aar`、两者自带的 G26 固件。

### 4.1 它能不能用在 G25 上

支持的证据：

- SDK 4.8 的 `assets/sdkConfig` 把 G26_PRO 固件标为 `#G25/G26`。【验】
- `LLVisionPlatformService` 对任何 `03E7:2150` 设备都加载 `FirmwareNameG26`，加载前不读型号。【验】
- SDK 用 EEPROM 里的 `ispID` 区分硬件：`B007` = G25A，`C002` = G25B 和 G26。【验】
- 两代固件都驱动 ICM20602 陀螺仪和 BH1721FVC 光线传感器。【验】

反面证据：

- G25 固件里有 `M10MO`、`imx214`、`ECX_336` 字样，G26 固件里都没有。【验】摄像头和屏幕是否兼容不能从字符串判断。
- G26 固件里有 `spi flash write` 字样，用途没查清。【未】
- 安防 APK 的旧配置只写了 G26，没写 G25。【验】

换固件后设备变成 `2E09:0041`，协议也不同：命令走接口 2 的 bulk（EP01 OUT / EP82 IN）。**现在的 App 不能直接用**，投屏、相机、传感器都要重新适配。

### 4.2 主机到眼镜的数据包

来自 `libdata.so` 的 `DataParser::write`。先发 12 字节包头，再发数据：

| 偏移 | 内容 |
|---:|---|
| 0–2 | 固定 `0D 0A 0C` |
| 3 | 命令号，AI 是 `0x0A` |
| 4–5 | 代码没有写入，含义未知 |
| 6–7 | CRC16（多项式 0x1021，初值 0，小端）；数据 ≥1024 字节时只算最后 1024 字节，命令号 4 除外 |
| 8–11 | 数据长度，u32 小端 |

AI 命令的数据以 `[服务号, 子命令]` 开头：1 上传模型，2 启动，3 停止，4 收结果，5 送一帧图，10 附加参数，11 查询资源；32 / 33 / 34 是上传 / 启动 / 停止的状态回报。上传模型时的完整打包格式还没有读（在 `Laffe` 类里）。

### 4.3 模型文件

格式：u16 小端 JSON 长度 + JSON 配置 + OpenVINO MYRIAD blob（魔数 `mcvm`，版本 4.5）。

| 文件 | 内容 |
|---|---|
| `QRScanner.bin`（447 KB） | 通用网络，2 个 SHAVE，1280×720 缩到 320×320。体积小，适合做第一个测试 |
| `faceDtr_DTR_720p.bin`（30.8 MB） | 人脸检测 10.1 MB（2 个 SHAVE）+ 跟踪 + 特征提取 20.7 MB（4 个 SHAVE，输出 256 个 fp16） |

自己的模型用 [LLvisionCompile](https://github.com/HowToLoveChina/LLvisionCompile) 转换。它自带的说明书写明支持 Caffe / TF / ONNX、74 种层、FP16、输入高宽不超过 720、1–8 个 SHAVE，并要求 Ubuntu 16.04 / 18.04。工具包里只有 `ma2x8x` 运行时，能否给 MA2450 出模型没有验证；OpenVINO 2019 R3 本身支持 MA2450。

### 4.4 其他文件

| 内容 | 来源 | 结果 |
|---|---|---|
| `G25_MainFW_1.9.2` | Glxss Live v1.2.8 | 原厂文件，与 1.9.1 **只差 5 个字节**，没有升级价值 |
| 行业版 APK | ARClub 网盘 | 与 `GLXSS ME.apk` 大小相同，没有新固件 |
| R10 / G26X / G30 / G40 / G40A 固件 | 安防 APK 或 SDK 4.8 | 其他机型用，**不要刷** |
| [ZeroMips/aiy-myriad](https://github.com/ZeroMips/aiy-myriad)（MIT） | GitHub | 同款芯片：SHAVE、DDR、DMA、摄像头和 YOLOX-Tiny 都跑通，经 SPI 启动 |
| [festeraeb/myriad-fw](https://github.com/festeraeb/myriad-fw)（Apache-2.0） | GitHub | 同款芯片，**经 USB 启动**自己的固件，还没启用 SHAVE |

- 所有 APK 里都没有带接口 7 的 G25 人脸固件。【验】
- 原厂更新服务器 `update.llvision.com` 已不可用。
- 这些 APK、固件和别人的客户端都放在 `_reference_/`，已加入 `.gitignore`，不进仓库。

## 5. 可行路线

| 路线 | 能得到什么 | 难点 |
|---|---|---|
| **A. 启动 G26 固件（推荐先试）** | 原厂推理服务，可换模型 | 是否兼容本机未知；App 要适配另一套协议 |
| **B. 只跑自己的程序** | 完整算力 | 显示、相机、声音全部没有 |
| **C. 给 1.9.1 加代码** | 保留现有功能，再加推理 | 要插入启动代码、找空闲内存、加 USB 数据通道，工作量最大 |

路线 A 的顺序：

1. 用现有固件读 EEPROM（`0xA1/0x07`，只读），看 `productID` 和 `ispID`。**如果不是 `B007` / `C002`，就停下。**
2. 查清 G26 固件什么时候会写 EEPROM 和 SPI flash。
3. 经用户同意后启动一次 G26 固件，只看能否枚举成 `2E09:0041`，再读版本。
4. 上传 `QRScanner.bin`，看能否收到结果。

风险：固件只进内存，断电就回到引导模式；但引脚或供电配置若与本机不同，仍可能伤到屏幕或摄像头，断电不能撤销这种损坏。

对 C 有利的条件：

- SHAVE 基本闲置；
- 主机可以直接发送明文镜像，AES 只在主机侧解密；目前没有见到设备校验签名的迹象【推】；
- 固件只进内存，断电就恢复到引导模式。但自写代码若误写外置存储仍有风险。

算力预期：228 ms/帧是 416×416 的 YOLOX-Tiny 在 600 MHz、11 个 SHAVE 下的成绩。眼镜的频率、散热和供电都不同，不能直接套用。

## 6. 未验证

- [ ] 本机 EEPROM 里的 `productID` / `ispID`。
- [ ] G26 固件能否在本机启动，屏幕和摄像头是否正常。
- [ ] G26 固件是否会自动写 EEPROM 或 SPI flash。
- [ ] 上传模型时的完整打包格式。
- [ ] 转换工具能否生成 MA2450 可用的模型。
- [ ] 真机上 SHAVE 的时钟和运行状态。
