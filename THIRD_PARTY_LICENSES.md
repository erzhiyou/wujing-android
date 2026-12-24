# 第三方开源组件与模型许可声明

本作品「雾镜」在端侧离线推理与工程基础中集成了以下开源模型与运行时库，均采用允许参赛及商业使用的宽松开源协议（MIT / Apache-2.0），不含任何非商用（NC）或传染性（GPL）组件：

## 一、第三方开源模型

1. **DehazeFormer-MCT**（图像去雾）
   - 来源：`IDKiro/DehazeFormer`（TIP 2023）
   - 许可证：**MIT License**
   - 集成方式：以 `dehazeformer_mct.tflite`（16.0 MB）运行于 LiteRT，在 256×256 分辨率预测 72 通道曲线参数并映射至目标分辨率。

2. **Depth Anything V2 Small**（单目相对深度估计）
   - 来源：`DepthAnything/Depth-Anything-V2`（`vits` 权重，ONNX 量化版 `onnx-community/depth-anything-v2-small`）
   - 许可证：**Apache License 2.0**（仅 Small 变体）
   - 集成方式：以 `depth_anything_v2_small_quantized.onnx`（26.0 MB）运行于 ONNX Runtime，用于远景雾感保留分区。

## 二、第三方运行时与基础库

- **ONNX Runtime Android**（`com.microsoft.onnxruntime:onnxruntime-android`）— **MIT License**
- **LiteRT (TensorFlow Lite)**（`com.google.ai.edge.litert:litert`）— **Apache License 2.0**
- **AndroidX / Material Components / Kotlin Coroutines** — **Apache License 2.0**

## 三、团队自研核心模块

- **ARP-DCP（多尺度主动辐射微扰暗通道）**：`Dcp.kt`，自主设计的多尺度微扰响应与天空/近景高亮保护去雾算法。
- **深度引导雾感保留与细节回填合成管线**：`Blender.kt`、`Processor.kt`。
- **昼夜场景自动路由、关键帧增益迁移与镜头内时间平滑**：`SceneDetect.kt`、`Processor.kt`、`FrameSampling.kt`。
- **全离线端侧工程化闭环与可回滚缓存事务**：`VideoExporter.kt`、`CacheTransaction.kt`、`FrameStore.kt`。
