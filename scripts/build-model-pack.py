#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build the LongMaoTrans offline FullPack zip (one import action installs all models).

Output (under resources/packs/):
  LongMaoTrans-FullPack-*.zip   ZIP_STORED, manifest.json is the first entry
  manifests/longmao-full.json   manifest copy
  index.json                    pack index
  SHA256SUMS                    sha256 of pack and source models
Usage: python scripts/build-model-pack.py
"""
import datetime
import hashlib
import json
import os
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PACK_VERSION = "1.0.0"
PACK_APP = "longmao"

# (source relative to project root, path inside zip, kind, target, required)
FILES = [
    ("resources/models/VoxNexus-MT-0.6B-Q4_0.gguf", "models/VoxNexus-MT-0.6B-Q4_0.gguf", "translation", "models", True),
    ("resources/models/ppocr/PP-OCRv6_det_small.onnx", "ocr/PP-OCRv6_det_small.onnx", "ocr_det", "ocr", True),
    ("resources/models/ppocr/PP-OCRv6_rec_small.onnx", "ocr/PP-OCRv6_rec_small.onnx", "ocr_rec", "ocr", True),
    ("resources/models/ppocr/ppocrv6_dict.txt", "ocr/ppocrv6_dict.txt", "ocr_dict", "ocr", True),
    ("resources/models/ppocr/ch_ppocr_mobile_v2.0_cls_mobile.onnx", "ocr/ch_ppocr_mobile_v2.0_cls_mobile.onnx", "ocr_cls", "ocr", True),
]


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def main():
    total = 0
    manifest_files = []
    missing = []
    for src_rel, arc, kind, target, required in FILES:
        src = os.path.join(ROOT, src_rel)
        if not os.path.isfile(src):
            missing.append(src_rel)
            continue
        size = os.path.getsize(src)
        total += size
        manifest_files.append({
            "path": arc,
            "kind": kind,
            "target": target,
            "required": required,
            "size": size,
            "sha256": sha256_file(src),
        })
    if missing:
        sys.exit("missing source files: " + ", ".join(missing))

    created = datetime.date.today().isoformat()
    manifest = {
        "schema": 1,
        "packId": "longmao-full",
        "displayName": "龙猫翻译 完整离线模型包",
        "packVersion": PACK_VERSION,
        "createdAt": created,
        "appVariants": [PACK_APP],
        "description": "一包导入全部模型：VoxNexus-MT-0.6B 翻译 + PP-OCRv6 small 文字识别（det/rec/dict/cls）",
        "estimatedInstallBytes": total,
        "files": manifest_files,
    }
    manifest_bytes = json.dumps(manifest, ensure_ascii=False, indent=2).encode("utf-8")

    packs_dir = os.path.join(ROOT, "resources", "packs")
    manifests_dir = os.path.join(packs_dir, "manifests")
    os.makedirs(manifests_dir, exist_ok=True)
    pack_name = "LongMaoTrans-FullPack-%s.zip" % PACK_VERSION
    pack_path = os.path.join(packs_dir, pack_name)
    tmp_path = pack_path + ".building"
    print("building %s (%.1f MB) ..." % (pack_name, total / 1_000_000.0))
    with zipfile.ZipFile(tmp_path, "w", compression=zipfile.ZIP_STORED, allowZip64=True) as zf:
        info = zipfile.ZipInfo("manifest.json", date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_STORED
        zf.writestr(info, manifest_bytes)
        for src_rel, arc, _, _, _ in FILES:
            src = os.path.join(ROOT, src_rel)
            zf.write(src, arc)
    os.replace(tmp_path, pack_path)

    pack_size = os.path.getsize(pack_path)
    pack_sha = sha256_file(pack_path)
    with open(os.path.join(manifests_dir, "longmao-full.json"), "wb") as f:
        f.write(manifest_bytes)
    index = {
        "schema": 1,
        "generatedAt": created,
        "format": "zip（ZIP_STORED，manifest.json 在根目录；仅一个离线完整模型包）",
        "packs": [{
            "packId": "longmao-full",
            "displayName": manifest["displayName"],
            "packVersion": PACK_VERSION,
            "file": pack_name,
            "size": pack_size,
            "sha256": pack_sha,
            "appVariants": [PACK_APP],
            "description": manifest["description"],
            "estimatedInstallBytes": total,
        }],
    }
    with open(os.path.join(packs_dir, "index.json"), "w", encoding="utf-8") as f:
        json.dump(index, f, ensure_ascii=False, indent=2)
    with open(os.path.join(packs_dir, "SHA256SUMS"), "w", encoding="utf-8") as f:
        f.write("%s  %s\n" % (pack_sha, pack_name))
        for src_rel, arc, _, _, _ in FILES:
            src = os.path.join(ROOT, src_rel)
            f.write("%s  %s\n" % (sha256_file(src), src_rel))
    # 自检：重新打开压缩包，确认首条目为 manifest.json，逐条目大小与 SHA-256 一致
    with zipfile.ZipFile(pack_path) as zf:
        names = zf.namelist()
        if not names or names[0] != "manifest.json":
            sys.exit("self-check failed: manifest.json is not the first entry")
        checked_manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        for fm in checked_manifest["files"]:
            data = zf.read(fm["path"])
            if len(data) != fm["size"] or hashlib.sha256(data).hexdigest() != fm["sha256"]:
                sys.exit("self-check failed: " + fm["path"])
    print("self-check OK: %d entries, manifest first, all sizes & sha256 match" % len(names))

    # 同时复制到 dist/ 便于交付（与 APK 放在一起）
    dist_dir = os.path.join(ROOT, "dist")
    os.makedirs(dist_dir, exist_ok=True)
    dist_path = os.path.join(dist_dir, pack_name)
    if os.path.abspath(dist_path) != os.path.abspath(pack_path):
        import shutil
        shutil.copyfile(pack_path, dist_path)
        print("copied to %s" % dist_path)
    print("OK: %s  size=%d sha256=%s" % (pack_path, pack_size, pack_sha))


if __name__ == "__main__":
    main()
