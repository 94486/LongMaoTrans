# 离线模型包

| 压缩包 | 大小 | SHA-256 | 内容 |
|---|---:|---|---|
| `LongMaoTrans-FullPack-1.0.0.zip` | 394,677,673 B | `78ef813d672e32e83d6b166a4ea508dd3992f5de5ec0aa5af82644ec2fce9895` | VoxNexus-MT-0.6B 翻译模型 + PP-OCRv6 small（det/rec/dict/cls） |

使用：把 zip 放到手机存储（如 `Download/`）→ 打开龙猫翻译 →「导入离线模型包」→ 选择该 zip，一次导入全部模型。

重建：`python scripts/build-model-pack.py`（清单见 `manifests/longmao-full.json`，索引见 `index.json`）。
