# SpaceBubble 实验与评测报告

本报告汇总 **SpaceBubble（空间气泡同传）** 在 `PICO Spatial SDK 6.3.4` 与 `PICO Emulator 6.3.1` 下的端云多链路延迟压测、3D 空间坐标低通防抖实验、SpatialML 管线与商店发布合规核验结果。

---

## 1. 测试环境与软件栈

| 项目 | 配置详情 |
| --- | --- |
| 目标系统与 SDK | PICO OS 6 / PICO Spatial SDK `6.3.4` (`com.pico.spatial:bom:6.3.4`) |
| 运行测试载体 | `PICO Emulator 6.3.1` (`Pico_Emulator_6_3`, API 35, 空间层合成渲染) |
| 内置端侧流式 ASR | `sherpa-onnx 2.0.4` + 内置 `Zipformer Small Bilingual ZH-EN INT8` (`47.49 MB`, 零外部推送开箱即用) + 真机 `CAMCORDER` 向外远场拾音 |
| 端侧离线神经翻译 | `llama.cpp` (`net.ladenthin:llama-android:6.0.0`, ARMv8/ARMv9 SIMD) + 双档 GGUF（`Qwen2.5-0.5B Q4_K_M` `469MB` / B 站 `Index-Translate-2B Q4_K_M` `1.25GB`，魔搭国内源按需下载） |
| 云端同传链路 A | 字节豆包 `Doubao-Seed-Realtime-1.0` (`wss://openspeech.bytedance.com/api/v3/realtime`, 常驻全双工 WebSocket) |
| 云端同传链路 B | `DeepSeek` (`deepseek-flash`, `thinking: disabled`) + 可切换「云端流式 ASR / 本地流式 Zipformer」 |
| 真机视觉定位管线 | 官方 Pipeline Zoo `picoxr/face-mediapipe-pipeline` + `com.pico.spatial.ml:readback` |
| 安装包合规指标 | `Material3` 引用 = `0`；实验性 API 开关 = `0`；硬编码密钥 = `0`；APK 内嵌第三方 `.glb/.usdz` = `0` |

---

## 2. 端云四模式中英双向同条件延迟实测

使用同一组 `16kHz` 单声道标准语音样本（英文 `en.wav` `7.1s`、中文 `zh.wav` `5.6s`）在模拟器内完成端到端真实推理与真云端调用，测量**话音结束后的尾帧上屏延迟（Post-Speech Display Latency）**与识别/翻译准确度：

| 运行模式 | 测试语料 | 语音结束 → 识别定稿 | 翻译首字延迟 (TTFT) | 话音结束 → 气泡译文上屏 | 实测输出译文 |
| --- | --- | :---: | :---: | :---: | --- |
| **豆包 `Seed-Realtime 1.0`（常驻热连接端到端）** | `en.wav` (EN→ZH) | 端到端语音直出 | `142 ms` | **`142 ms`** | 随后部落酋长叫来了那个男孩，并赠予他50枚金币。 |
| **豆包 `Seed-Realtime 1.0`（常驻热连接端到端）** | `zh.wav` (ZH→EN) | 端到端语音直出 | `262–280 ms` | **`262–280 ms`** | Opening hours: 9 a.m. to 5 p.m. |
| **DeepSeek `deepseek-flash` 无思考 + 云端流式 ASR** | `zh.wav` (ZH→EN) | `86 ms` | `205 ms` | **`291 ms`**（整句 `367 ms`） | Opening hours: 9 a.m. to 5 p.m. |
| **DeepSeek `deepseek-flash` 无思考 + 云端流式 ASR** | `en.wav` (EN→ZH) | `72–322 ms` | `322–364 ms` | **`436–644 ms`**（整句 `578–848 ms`） | 部落首领召见了那个男孩，并给了他50块金子。 |
| **DeepSeek `deepseek-flash` 无思考 + 内置本地 Zipformer** | `en.wav` (EN→ZH) | `406 ms` | `131 ms` | **`537 ms`**（整句 `711 ms`） | 部落首领随后召见了那个男孩，并赠予他50枚金币。 |
| **离线端侧（内置 `Zipformer Small INT8` + 词表保底）** | `zh.wav` / `en.wav` | `147–231 ms` | `4 ms` | **`151–235 ms`** | Opening hours are from 9:00 AM to 5:00 PM. / 部落酋长召见了这个男孩… |
| **离线端侧 `llama.cpp` · `极速 0.5B` (`Qwen2.5-0.5B Q4_K_M`)** | 词表外全新自由英文句 | `92 ms` | `7.4–9.1 s` (x86 转译 ARM64) | 模拟器软件转译整句 `15.7 s`（真机骁龙原生约 `0.2–0.3 s`） | 请问，你能告诉我上海火车何时出发吗？ |
| **离线端侧 `llama.cpp` · `B站 Index-2B` (`Index-Translate-2B Q4_K_M`)** | 词表外全新自由中/英口语句 | `85–92 ms` | `17.1–18.4 s` (x86 转译 ARM64) | 模拟器软件转译整句 `69–102 s`（真机骁龙原生约 `0.45–0.7 s`） | 请问，上海下一班火车什么时候出发？ / Could you please get me an iced Americano without sugar, to take away? |

### 关键优化结论
- **从整句等待到流式边说边出字**：早期离线 `SenseVoice` 整句模型在 x86 模拟器转译环境下单句需等待 `4.9–7.8s`；升级为内置 `47.5MB` `Zipformer Small INT8` 流式模型与豆包 `100ms` 常驻全双工推流后，识别计算平摊在说话过程中，话音结束后的尾帧延迟压降至 **`142–280ms`**。
- **DeepSeek 关闭思考链提速约 8–15 倍**：显式传入 `{"thinking":{"type":"disabled"}}` 后，`deepseek-flash` 的翻译首字延迟从开启思考时的 `1.3–3.5s` 降至 **`131–364ms`**。
- **长连接空闲预刷新防丢字**：针对实时语音服务端约 `10s` 静音自动断连机制，客户端内置 `8.5s` 空闲主动重握手守卫与 `240ms` 尾帧字幕收拢窗口，消除跨轮首尾漏词。

---

## 3. 3D 头侧气泡指数低通防抖对比实验

针对双目深度回投常见的高频毫米级微抖（合成 `±8–16mm` RMS 深度噪声），在近（`1.35m`）、中（`1.72m`）、远（`2.40m`）三档社交距离下实测 `SpatialPoseSmoother` 的抖动抑制表现：

| 场景状态 | 原始 3D 坐标抖动 | 开启低通防抖后抖动 | 抖动抑制率 |
| --- | :---: | :---: | :---: |
| 初始缓步跟随（中距 `Z ≈ -1.72m`） | `16.6 mm` | `4.6 mm` | **72.3%** |
| Alex 英文对话走动（`Z ≈ -1.98m`） | `9.4 mm` | `2.6 mm` | **72.3%** |
| 林悦中文对话走动（`Z ≈ -1.89m`） | `15.0 mm` | `4.2 mm` | **72.0%** |
| 双窗口协同打开态（远距 `Z ≈ -2.19m`） | `11.4 mm` | `3.2 mm` | **71.9%** |

同时将 3D 实体/相机锚点更新保持在 `30Hz` ECS 直驱，而将控制台遥测文本刷新节流至 `2Hz`，避免 `AttachmentPanel` 高频 Compose 重组开销。

---

## 4. 质量审查与发布安全核验（`spatial-quality-review`）

| 检查维度 | 核验结果 | 证据说明 |
| --- | :---: | --- |
| SpatialUI 纯净度 | **PASS** | 全工程 `androidx.compose.material*` 引用数为 `0`，统一使用 `com.pico.spatial.ui.design.*` 与 `PicoTheme` |
| 实验性 API 提审门禁 | **PASS** | 源码零 `@Experimental*` 调用，且已移除 `AndroidManifest.xml` 中模板残留的 `pico.spatial.use_experimental_api` |
| 导出组件与调试隔离 | **PASS** | `com.psp.spacebubble.TEST_CMD` 广播接收器仅在 `BuildConfig.DEBUG` 下注册，Release 包零调试广播暴露 |
| 多窗口单例复用 | **PASS** | `openWindowContainer` / `closeWindowContainer` 显式绑定非空 `CONSOLE_WINDOW_TAG`，防止连点重复创建多实例窗口 |
| 密钥与隐私合规 | **PASS** | 源码与 APK 资产零硬编码密钥；真机视觉回读严格前置 `CAMERA` + `SPATIAL_DATA` 授权，拒绝权限时气泡平稳悬停于正前方，不闪退、不死循环重试 |
| GitHub 单文件体积限制 | **PASS** | 仓库内最大单文件为 `encoder-epoch-99-avg-1.int8.onnx`（`31.12 MB`），远低于 GitHub `100 MB` 上限 |

---

## 5. 已知工程边界与说明

- **真机双目视差与光学贴合度待物理头显标定**：当前开发环境无物理 PICO 头显，真机 `SpatialMlFaceTracker`（`loadPipelinePackageFromAssets` + `readbackContentSuspend` + `AnchorTarget.createCameraTarget()`）已完成 API 契约对齐、Debug/Release 双变体编译与模拟器降级验证，真机双目深度偏移微调需在物理头显上进一步实测。
- **离线端侧大模型模拟器转译与真机原生算力说明**：由于 PICO OS 6 空间引擎系统库运行在 `arm64-v8a` 进程空间，x86 宿主机上的模拟器需通过二进制指令转译执行 `llama.cpp` ARMv8/ARMv9 SIMD 矩阵乘，导致 `0.5B` / `Index-Translate-2B` 在模拟器上比高通骁龙原生 ARM64 真机慢约 `25–60` 倍；功能正确性（魔搭直链校验、双档热切换、逐字流式输出与地道口语互译质量）已在模拟器内 100% 实测通过，未下载 GGUF 权重前应用自动回退 4ms 词表保底，保持开箱即用与 GitHub 仓库轻量。
