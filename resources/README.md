# 本地资源（模型与许可）

本目录随开发工程保存模型许可与离线包清单。**模型二进制（`models/`）与离线压缩包（`packs/*.zip`）体积较大且受各自许可约束，不随 git 仓库提交**；本地开发请自行把模型放到 `resources/models/`（目录结构如下），再用 `scripts/build-model-pack.py` 生成离线包。

```
resources/
├─ models/
│  ├─ VoxNexus-MT-0.6B-Q4_0.gguf          # 346 MB  VoxNexus-MT 翻译模型（VoxNexus MT Community License 1.0）
│  └─ ppocr/
│     ├─ PP-OCRv6_det_small.onnx          # 9.9 MB  PP-OCRv6 文本检测（Apache-2.0）
│     ├─ PP-OCRv6_rec_small.onnx          # 21.2 MB PP-OCRv6 文本识别（Apache-2.0）
│     ├─ ppocrv6_dict.txt                 # 75 KB   识别字典（中/英/日）
│     └─ ch_ppocr_mobile_v2.0_cls_mobile.onnx # 0.6 MB 文本行方向分类（可选）
├─ licenses/
│  ├─ voxnexus-mt/                        # VoxNexus 模型/引擎许可与 NOTICE
│  └─ rapidocrlite/                       # RapidOCRLite / PP-OCRv6 Apache-2.0 许可与 NOTICE
└─ packs/
   ├─ LongMaoTrans-FullPack-1.0.0.zip     # 一包导入全部模型（约 395 MB，ZIP_STORED，manifest.json 在根目录）
   ├─ manifests/longmao-full.json         # 包清单副本
   ├─ index.json                          # 模型包索引（大小、SHA-256、适用 App）
   └─ SHA256SUMS                          # 包与源文件校验值
```

- 模型包由 `python scripts/build-model-pack.py` 生成，导入时 App 会校验 `manifest.json`（schema=1、appVariants 含 `longmao`）、存储空间、逐文件大小与 SHA-256。
- 模型导入后的存放位置：`Android/data/com.longmaotrans.app/files/models/` 与 `.../files/ocr/`。
