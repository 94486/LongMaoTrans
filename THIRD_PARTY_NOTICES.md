# Third-Party Notices

龙猫翻译（LongMaoTrans）原创代码采用 **MITNC-1.0（MIT + NO CLAUDE License，SPDX：`LicenseRef-MITNC-1.0`）**，见根目录 `LICENSE`。

本应用包含或依赖以下第三方组件与模型。分发本应用或其二进制时请保留本说明，并遵守对应许可证原文。

## Native libraries（`app/src/main/jniLibs/arm64-v8a/`）
| 组件 | 版本/来源 | 许可证 |
|---|---|---|
| VoxNexus-MT engine（`libvoxnexus_cli.so`、`libvoxnexus-mt.so`、`libllama.so`、`libggml.so`、`libggml-base.so`、7 个 `libggml-cpu-android_*.so`、`libc++_shared.so`） | VoxNexus MT v0.1.3 android-arm64-v8a 官方包（CLI 可执行入口改名 `libvoxnexus_cli.so`） | Engine: MIT License（原文见 `resources/licenses/voxnexus-mt/ENGINE-LICENSE`）；llama.cpp / ggml 为 MIT License；LLVM libc++ 为 Apache-2.0 with LLVM Exceptions |
| RapidOCRLite（`libppocr_jni.so`） | RapidAI/RapidOCRLite v5.0.0a18（纯 C++20 OCR 引擎，无 ONNX Runtime/OpenCV）+ JNI 包装（与 HyTrans 工程 `third_party/ppocr_jni/` 相同） | Apache License 2.0（原文见 `resources/licenses/rapidocrlite/LICENSE`） |

## Models（APK 不内置模型，随 `resources/packs/LongMaoTrans-FullPack-1.0.0.zip` 分发并由 App 导入）
| 模型 | 来源 | 许可证 / 说明 |
|---|---|---|
| VoxNexus-MT-0.6B-Q4_0（`VoxNexus-MT-0.6B-Q4_0.gguf`） | VoxNexus MT 0.6B（T5Gemma 2，33 语言），https://huggingface.co/VoxNexus/VoxNexus-MT-0.6B-GGUF | **VoxNexus MT Community License 1.0 + Gemma Terms of Use**：非商业及评估免费；免费商用限年营收（含关联方）≤ 100 万美元且须在首次使用前注册；产品须展示 “Powered by VoxNexus”；超过需企业许可；再分发与衍生模型受限。完整文本见 `resources/licenses/voxnexus-mt/`（`VoxNexus-LICENSE`、`VoxNexus-GEMMA_TERMS`、`VoxNexus-NOTICE`、`ENGINE-LICENSE`） |
| PP-OCRv6 small det / rec / dict 与 PP-OCRv4 mobile textline 方向分类模型（`PP-OCRv6_det_small.onnx`、`PP-OCRv6_rec_small.onnx`、`ppocrv6_dict.txt`、`ch_ppocr_mobile_v2.0_cls_mobile.onnx`） | RapidAI/RapidOCR ModelScope v3.10.0 / v3.9.2（上游 PaddleOCR / 百度飞桨）；随 FullPack 模型包分发 | Apache License 2.0（见 `resources/licenses/rapidocrlite/`） |

## UI / 字体
- 界面未内置第三方字体或图标库；图标为自制 Android 矢量图。

## 说明
- 模型文件的 SHA-256 见 `resources/packs/SHA256SUMS` 与 `resources/SHA256SUMS`。
- 应用内「开源许可与模型声明」页与 `assets/licenses/` 同步展示上述许可摘要与原文。
