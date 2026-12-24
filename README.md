# 雾镜 Wujing v5.0（Android 全离线 AI 影像去雾工作台）

面向移动端影像创作与行业巡检的**全离线、可解释、可控雾感** AI 图片与视频去雾工具。

> **核心理念**：把雾，留在你想留的地方。  
> **隐私承诺**：全部推理与合成均在设备本地完成，`AndroidManifest.xml` **未声明 `INTERNET` 权限**，照片与视频绝不离开手机。

## 快速下载（直接安装 / 源码包）

- **Android 手机安装包（直接安装）**：[wujing-5.0-arm64-release.apk](https://github.com/erzhiyou/wujing-android/releases/download/v5.0/wujing-5.0-arm64-release.apk)（`69.1 MB`，`versionCode=21`，仅 `arm64-v8a`，Android 7.0+）
- **完整干净源码包**：[wujing-5.0-source.zip](https://github.com/erzhiyou/wujing-android/releases/download/v5.0/wujing-5.0-source.zip)（`31.6 MB`，含 54 个文件与两个端侧模型）
- **全部发布说明与 SHA-256 校验**：[Releases · v5.0](https://github.com/erzhiyou/wujing-android/releases/tag/v5.0)

---

## 核心特性

- **双机制物理-神经融合（v5.0）**
  - **DehazeFormer-MCT**（MIT）：在 `256×256` 上预测 72 通道空间自适应色彩曲线，通过多核并行三线性插值 `mctCurveMap` 映射到全分辨率原图，避免低清直出放大发糊。
  - **自研 ARP-DCP**（多尺度主动辐射微扰暗通道）：线性辐射空间稳健大气光估计 + 四尺度虚拟薄雾微扰 + 天空/白物保护 + `O(W×H)` 单调队列最小值滤波。
  - **三重门控路由**：夜景/暗光退让（`darkRatio >= 0.22` 或平均亮度 `<= 58`）+ 分布外高光防过暗门控（`oodExposureGate`）+ 重残雾物理兜底门控（`residualRescueGate`）；常规实拍零污染紧贴 MCT，分布外强雾自动物理兜底。
  - **白盒诊断胶囊**：照片编辑页实时显示端侧各模块耗时（MCT / ARP / 深度）与物理门控路由状态。
- **深度引导可控雾感**
  - 集成 **Depth Anything V2 Small**（Apache-2.0 量化 ONNX）估计单目相对视差，按远近分区调节去雾强度与远景雾感保留。
  - 支持原片 / 处理后 / 分区强度热力图 / 手指拖拽分屏对比 / 长按预览对比原片。
  - 激活照片页**微纹理细节回填**（`applyMicroDetail`）与三档全分辨率长边上限（快速 `1080px` / 标准 `1600px` / 精细 `2048px`）。
- **双场景批量工作台与系统相册直达**
  - 首页一键切换「文旅创作（远景留雾）」与「巡检 / 行车透视（全量穿透）」。
  - 多图批处理采用「第 1 张试调定参 → 一键导出批量对比/批量成片」模式，支持系统相册 `ACTION_VIEW` / `ACTION_SEND` / `ACTION_SEND_MULTIPLE` 直接分享导入。
- **视频级工程可靠性**
  - 96 帧共享采样预算、关键帧低频去雾增益迁移（防运动重影）、切镜感知时间平滑（防闪烁）。
  - `CacheTransaction` 独立临时目录写入 + 完整性校验 + 原子替换提交，异常崩溃自动回滚恢复。
  - 任务全程支持返回键最高优先级即时中止；`MediaCodec.getInputImage()` 硬件编码防偏色 + 原声直通复制。

---

## 七大数据集定量评测（325 对图像，长边限幅 640px，PSNR dB / SSIM）

| 数据集 | 样本数 | 原图 Hazy | 旧版 DCL | 纯神经 MCT | 自研 ARP-DCP | 雾镜 v5.0 融合 |
|---|---:|---:|---:|---:|---:|---:|
| **DenseHaze**（真实浓雾） | 55 | 9.68 / 0.4021 | 11.95 / 0.3812 | 26.76 / 0.7662 | 11.76 / 0.4763 | **26.47 / 0.7643** |
| **IHAZE**（真实室内） | 30 | 14.36 / 0.7032 | 15.92 / 0.5949 | 33.07 / 0.9587 | 17.26 / 0.8021 | **33.05 / 0.9588** |
| **NHHAZE**（非均匀真实雾） | 55 | 11.63 / 0.4705 | 12.17 / 0.2654 | 27.16 / 0.8474 | 13.31 / 0.5850 | **27.14 / 0.8475** |
| **OHAZE**（真实室外） | 45 | 13.87 / 0.6426 | 14.70 / 0.3612 | 31.05 / 0.9175 | 17.05 / 0.7838 | **31.01 / 0.9177** |
| **SOTS_outdoor**（室外标准） | 50 | 16.13 / 0.8155 | 16.02 / 0.5420 | 31.10 / 0.9724 | 20.93 / 0.8897 | **31.10 / 0.9724** |
| **Synthetic_Test**（分布外强雾） | 50 | 14.48 / 0.8594 | 10.17 / 0.6233 | 14.86 / 0.8426 | **15.84 / 0.8571** | **15.47 / 0.8536** |
| **Synthetic_NonUniform**（非均匀分布外） | 40 | 14.78 / 0.8652 | 10.33 / 0.6291 | 14.58 / 0.8399 | **16.17 / 0.8580** | **15.27 / 0.8521** |

- 公开实拍集上紧贴纯 MCT（`IHAZE` / `NHHAZE` / `OHAZE` SSIM 微幅反超）；
- 分布外强雾集上稳定反超纯 MCT **`+0.61 ~ +0.69 dB`**；
- `vivo V2157A`（Android 14 / `arm64-v8a`）实测 `dense_05`（`1024×768`）总耗时 **`2.57s`**（`MCT 1618ms · ARP 734ms · 深度 217ms`），78.6 万像素多核曲线映射约 `55ms`。

---

## 工程结构

```text
app/src/main/
├── assets/models/
│   ├── dehazeformer_mct.tflite                   # DehazeFormer-MCT (MIT, 16.0 MB)
│   └── depth_anything_v2_small_quantized.onnx    # Depth Anything V2 Small (Apache-2.0, 26.0 MB)
├── java/com/wujing/app/
│   ├── MainActivity.kt        # 单 Activity 多页面暗夜影室 UI、手势、诊断胶囊、系统分享与批处理
│   ├── DclEngine.kt           # LiteRT + ONNX Runtime 端侧推理与多核并行 mctCurveMap
│   ├── Dcp.kt                 # 自研 ARP-DCP 算法与双机制物理-神经融合
│   ├── PhotoSession.kt        # 照片全分辨率会话、深度权重上采样与微纹理细节回填
│   ├── Processor.kt           # 视频/照片管线、关键帧增益迁移与导出合成
│   ├── Blender.kt             # 深度引导雾感权重、切镜平滑、热力图与分屏合成
│   ├── SceneDetect.kt         # 白天/夜景自动检测（与 Dcp 门控阈值对齐）
│   ├── VideoExporter.kt       # MediaCodec 硬件编码与原声直通
│   ├── VideoFrames.kt         # 帧解码、EXIF 方向纠正与画幅适配
│   ├── FrameStore.kt          # 视频帧缓存读写
│   ├── FrameSampling.kt       # 96 帧共享采样预算
│   ├── CacheTransaction.kt    # 独立临时目录事务提交与启动自恢复
│   ├── ImageOps.kt            # 盒式模糊与图层叠加
│   └── Ui.kt                  # 暗夜影室视觉组件
└── AndroidManifest.xml        # 零 INTERNET 权限，支持相册分享/打开直达
```

---

## 构建与测试

### 环境要求
- JDK 17
- Android SDK（`compileSdk = 37`, `minSdk = 24`, `targetSdk = 37`）
- ARM64 Android 真机（仅打包 `arm64-v8a`）

### 常用命令

```bash
# 运行 JVM 单元测试（32/32 通过）
./gradlew :app:testDebugUnitTest

# 构建 Debug APK
./gradlew :app:assembleDebug

# 构建 Release APK（未配置签名时输出未签名包）
./gradlew :app:assembleRelease
```

### Release 签名配置（可选，请勿提交密钥）
仓库不包含签名私钥与密码。如需正式签名构建，可在本地根目录创建 `keystore.properties`（已被 `.gitignore` 忽略），或通过环境变量传入：

```properties
storeFile=wujing-release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

对应环境变量：`WUJING_STORE_FILE`、`WUJING_STORE_PASSWORD`、`WUJING_KEY_ALIAS`、`WUJING_KEY_PASSWORD`。

---

## 开源许可与原创性说明

详见 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)：
- **DehazeFormer-MCT**：MIT License
- **Depth Anything V2 Small**：Apache License 2.0（仅 Small 变体）
- **ONNX Runtime Android**：MIT License
- **LiteRT / AndroidX / Material / Kotlin Coroutines**：Apache License 2.0
- 其余算法（ARP-DCP、双机制物理-神经融合）、可控雾感合成与端侧工程代码均为团队自主实现。
