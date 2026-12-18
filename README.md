# SpaceBubble · 空间气泡同传

> **PICO Space Program 2026 — PICO Spatial 原生空间应用赛道作品**
> 基于 **PICO Spatial SDK 6.3.4 (Kotlin + Compose + SpatialUI)** 与 **SpatialML (`com.pico.spatial.ml:readback`)** 构建的全空间双语实时同传应用。

---

## 核心特性

### 1. 全空间（Mixed Reality）3D 人头锚点与防抖跟随
- **全空间悬浮聊天气泡**：采用 `DefaultStage`（`StageStyle.Mixed`）全空间架构，将 Google Material 3 深色毛玻璃风格的双语聊天气泡（`AttachmentPanel`）锚定在说话人头侧的 3D `XYZ` 空间坐标，不遮挡人脸视线。
- **真机 SpatialML NPU 坐标回读**：内置官方校验通过的 `face-mediapipe-pipeline` 管线包（NPU 人脸检测 + `uvTo3DInCameraSpace` 双目深度回投），通过运行时 `CAMERA` + `com.picovr.permission.SPATIAL_DATA` 授权与 `readbackContentSuspend()` 读取相机空间 3D 坐标，驱动 `AnchorEntity(AnchorTarget.createCameraTarget())` 实时跟随真人；尚未锁脸或仅授予录音权限时，气泡平稳悬停在正前方舒适视野。
- **低通空间防抖与纯净双模架构**：内置 `SpatialPoseSmoother` 指数低通滤波器，将双目深度估计常见的高频毫米级抖动压低约 **72%–80%**（`~13–16mm → ~2.6–4.6mm`）；安装包与代码仓库内 **0 个第三方 3D 演示模型**，真机透视零假人干扰，模拟器环境支持按需外挂写实说话人进行走动与多距离（`1.3m / 1.7m / 2.4m`）评测。

### 2. 端云三通道中英实时互译（内置离线流式 + 双云端亚秒级同传）
- **豆包 `Seed-Realtime 1.0` 常驻全双工同传**：直连 `wss://openspeech.bytedance.com/api/v3/realtime` 常驻热连接（自动空闲保活刷新），麦克风以 `100ms` 原始 `16kHz PCM16` 零等待持续推流，说话过程中实时滚动显示原文，话音刚落 **`142–280ms`** 定稿输出译文，并即时发送 `response.cancel` 抑制冗余语音播报。
- **DeepSeek（`deepseek-flash` 无思考极速模式 + 双 ASR 源切换）**：显式关闭思考链（`thinking: {"type":"disabled"}`），支持在控制台一键切换 **「云端流式 ASR」**（默认，端到端首字上屏 **`291–644ms`**）与 **「本地流式 Zipformer」**（端到端首字上屏 **`537ms`**，断网或未配豆包 Key 时自动无缝回退）。
- **离线端侧（装包即用 + `llama.cpp` 双档端侧大模型）**：APK 内置 **`47.5MB` `sherpa-onnx` `Zipformer Small INT8` 中英双语流式语音识别模型**（无需手工推送，边说边出字，尾帧 **`151–235ms`**），并集成独立 **`llama.cpp`（`llama-android 6.0.0`，含 ARMv8/ARMv9 SIMD 内核，与 `libonnxruntime.so` 零冲突）** 端侧流式翻译引擎，支持在控制台一键从魔搭国内源下载或切换 **`极速 0.5B`（`Qwen2.5-0.5B Q4_K_M`，469MB）** 与 **B 站 `Index-Translate-2B`（`Q4_K_M`，1.25GB）** 实现断网任意自由口语互译（未下载权重前自动保留 4ms 常用语词表保底）。
- **面向头显面对面交谈的向外远场拾音**：针对 PICO 头显 4 麦克风空间阵列，真机收音优先绑定 **`AudioSource.CAMCORDER`（与外置双目摄像头同朝向的远场拾音通道）** 并配柔和远场增益保护，避免系统近场通话降噪把 `1.5–2.5m` 外对面说话人的声音当作背景噪音滤除（模拟器自动回退宿主机 `MIC`）。

### 3. 纯正 SpatialUI 多窗口协同与硬件算力域隔离
- **极简三键悬浮主控坞 + 独立双栏控制台窗口**：主视野底部悬浮坞仅保留 `实时同传`、`端侧 / DeepSeek / 豆包` 引擎切换（支持收音中途无感热切换）与 `设置与记录` 三项核心操作；点击即可唤出单例 `WindowContainer` 双栏控制台（`940dp × 650dp`），左侧浏览完整双语会话流，右侧配置本地掩码 API Key、切换 DeepSeek ASR 来源并管理空间定位与视觉权限。
- **XR 硬件算力域隔离**：`Adreno GPU` 100% 留给 `90Hz` 双目立体渲染与空间毛玻璃合成；`Hexagon NPU` 专供系统 6DoF SLAM 与 `570KB` SpatialML 人脸定位管线；空闲 `ARM64 CPU` 按需运行内置 `INT8` 流式语音识别，联网时由全双工云端卸载重度推理。
- **严格商店合规与密钥安全**：全工程 **零 `Material3` 混用**、**零实验性 API 开关残留**、**零硬编码密钥**（API Key 仅保存在设备私有 `SharedPreferences`，正式版自动屏蔽 `TEST_CMD` 调试广播）。

```mermaid
flowchart LR
    Mic["4麦向外远场拾音 (真机 CAMCORDER / 16kHz)"] -->|"100ms PCM 直推"| WS["豆包 Seed-Realtime 1.0 常驻 WS"]
    Mic -->|"100ms 流式帧"| Zip["内置 Zipformer Small INT8 (47.5MB CPU)"]
    WS -->|"端到端同传 142-280ms"| Store["SpaceBubbleStore 响应式状态"]
    WS -->|"云端流式 ASR 86ms"| DS["DeepSeek Flash (无思考 SSE)"]
    Zip -->|"本地流式 ASR / 断网回退"| DS
    Zip -->|"端侧自由句流式推理"| Llama["llama.cpp 端侧 GGUF (0.5B / B站 Index-2B)"]
    Llama -->|"100% 断网神经互译"| Store
    DS -->|"首字上屏 291-644ms"| Store
    VST["双目 VST + 深度图 (真机 Hexagon NPU)"] -->|"face-mediapipe-pipeline + Readback"| Smooth["SpatialPoseSmoother 低通防抖"]
    Smooth -->|"CameraTarget Anchor / 模拟器仿真"| Bubble["头侧 SpatialUI 毛玻璃双语气泡"]
    Store --> Bubble
    Store --> Console["独立双栏 WindowContainer 控制台"]
```

---

## 模拟器实测画面

| 豆包 Seed-Realtime 常驻长连接（EN → 中文） | 豆包 Seed-Realtime 动态薄荷绿主题（中文 → EN） |
| :---: | :---: |
| ![Doubao EN to ZH](docs/screenshots/06_doubao_seed_realtime_live.png) | ![Doubao ZH to EN](docs/screenshots/07_doubao_zh_to_en_live.png) |

| DeepSeek Flash 无思考极速流式 + 精简三键主控坞 | 端侧 B 站 Index-Translate-2B 离线自由句互译 |
| :---: | :---: |
| ![DeepSeek Flash Live](docs/screenshots/05_deepseek_flash_live.png) | ![Offline Index-Translate-2B](docs/screenshots/08_offline_llama_free_en.png) |

| 独立双栏控制台（双语会话流 + 双源 ASR + 双档端侧 GGUF 管理） |
| :---: |
| ![Multi-Window Console](docs/screenshots/04_multiwindow_console.png) |

---

## 代码结构

```text
app/src/main/
├── AndroidManifest.xml                      # StageStyle.Mixed 全空间配置与 CAMERA / SPATIAL_DATA / RECORD_AUDIO 声明
├── assets/
│   ├── SpatialML/face-mediapipe-pipeline/   # 官方校验通过的双目 3D 人脸定位 NPU 管线包
│   ├── models/zipformer_small/              # 内置 47.5MB 中英双语流式 Zipformer Small INT8 模型
│   └── test_wavs/                           # 标准 16kHz 单声道中英文基准测试语音 (en.wav / zh.wav)
└── java/com/psp/spacebubble/
    ├── Main.kt                              # 注册 DefaultStage 全空间主场景 + 单例 WindowContainer 控制台
    ├── platform/
    │   ├── SpatialApplication.kt            # SpatialUI 应用入口
    │   └── LaunchActivity.kt                # 真机首次启动运行时权限引导
    ├── content/HomeStage.kt                 # 全空间 30Hz 锚点驱动、相机锚点切换、麦克风热切换与 Debug 评测钩子
    ├── spatial/
    │   ├── SpatialMlFaceTracker.kt          # 真机 SpatialML 会话、管线链式提交与 frame_pose / post_det 张量回读
    │   ├── SpatialPermissionHelper.kt       # CAMERA / SPATIAL_DATA / RECORD_AUDIO 运行时权限快照与按需补授权
    │   └── SpatialRuntimeBridge.kt          # SpatialPoseSmoother 指数防抖滤波与模拟器 3D 轨迹发生器
    ├── audio/SenseVoiceAsrEngine.kt         # CAMCORDER 向外远场拾音、内置流式 Zipformer 解码与 100ms 麦克风推流
    ├── translation/
    │   ├── DoubaoSeedRealtimeClient.kt      # 豆包 Seed-Realtime 1.0 常驻全双工 WebSocket（同传 + 云端流式 ASR 双模）
    │   ├── LocalLlamaTranslator.kt          # llama.cpp 端侧 GGUF 流式神经翻译引擎与魔搭国内源一键下载器
    │   └── TranslationRouter.kt             # DeepSeek 无思考 SSE 流式翻译、端侧 llama.cpp 与词表保底统一路由
    ├── state/
    │   ├── SpaceBubbleState.kt              # 单一数据源全局响应式状态机
    │   └── ApiConfigStore.kt                # 本地私有 SharedPreferences 密钥持久化（源码零硬编码）
    └── ui/
        ├── SpeakerBubblePanel.kt            # 头侧双语毛玻璃聊天气泡（AttachmentPanel）
        ├── ControlDockPanel.kt              # 底部三键悬浮胶囊控制坞（AttachmentPanel）
        ├── TranscriptConsoleWindow.kt       # 独立双栏控制台窗口（会话流 + API/ASR 配置 + 空间定位控制）
        └── AppColors.kt                     # 面向 MR 透视环境优化的双说话人动态玻璃色板
```

---

## 快速构建与复现指南

### 环境要求
- JDK 21、Android SDK 35、PICO Spatial SDK `6.3.4`（`com.pico.spatial:bom:6.3.4`）
- `@picoxr/pico-cli 1.0.0` + `PICO Emulator 6.3.1`（或搭载 PICO OS 6 的 PICO 头显真机）

### 1. 编译 Debug / Release 安装包
内置流式双语语音模型已随 `assets/models/zipformer_small/` 一并打包，开箱即用：
```bash
./gradlew :app:assembleDebug :app:assembleRelease
```

### 2. 安装与启动（PICO Emulator 示例）
```bash
pico-cli emulator start --avd Pico_Emulator_6_3 -y
pico-cli app install app/build/outputs/apk/debug/app-debug.apk --device emulator-5554 --replace --grant-permissions
pico-cli app launch com.psp.spacebubble --device emulator-5554
```

### 3. 配置云端密钥（可选，未配置时默认运行内置离线端侧模式）
可在应用内点击底部 **「设置与记录」** 在右侧面板直接输入密钥，或在本地调试时通过设备私有目录注入（切勿提交至代码仓库）：
```json
{
  "deepseek_api_key": "<YOUR_DEEPSEEK_API_KEY>",
  "deepseek_model": "deepseek-flash",
  "deepseek_asr_source": "cloud",
  "doubao_api_key": "<YOUR_DOUBAO_SPEECH_API_KEY>",
  "doubao_model": "doubao-seed-realtime-1.0"
}
```

### 4. Debug 自动化基准测试指令（仅 Debug 构建生效）
```bash
# 切换引擎：engine_offline | engine_deepseek | engine_doubao
adb -s emulator-5554 shell am broadcast -a com.psp.spacebubble.TEST_CMD --es cmd engine_doubao
# 注入标准中英文测试音频：wav_en | wav_zh | wav_en_stream | wav_zh_stream
adb -s emulator-5554 shell am broadcast -a com.psp.spacebubble.TEST_CMD --es cmd wav_en
adb -s emulator-5554 shell am broadcast -a com.psp.spacebubble.TEST_CMD --es cmd wav_zh
# 唤出独立双栏控制台窗口
adb -s emulator-5554 shell am broadcast -a com.psp.spacebubble.TEST_CMD --es cmd open_console
```

详细端到端实测延迟对比、3D 防抖数据与已知工程边界请参见 [实验与评测报告](docs/EXPERIMENT_REPORT.md)。
