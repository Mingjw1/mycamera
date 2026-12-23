#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Detailed Image Quality & Anomaly Inspector for MyCamera Captures.
Analyzes every captured photo in a test run and provides explicit diagnostics on:
  1. Camera freeze / hang (相机卡死)
  2. Image corruption / decoding defects (花图 / 坏图)
  3. Color anomalies & cast (颜色异常 / 绿屏 / 偏色)
"""

import argparse
import glob
import json
import os
import sys
import numpy as np
import cv2
from PIL import Image


def analyze_photo(path):
    filename = os.path.basename(path)
    file_bytes = os.path.getsize(path)

    # 1. Integrity check (花图 / 坏块 / 截断)
    pil_ok = False
    pil_err = None
    try:
        with Image.open(path) as img:
            img.verify()
        pil_ok = True
    except Exception as e:
        pil_err = str(e)

    cv2_img = cv2.imread(path)
    cv2_ok = cv2_img is not None

    if not cv2_ok or not pil_ok:
        return {
            "file": filename,
            "bytes": file_bytes,
            "status": "IMAGE_CORRUPTED (花图/解码失败)",
            "integrity": f"FAILED (PIL: {pil_ok}, CV2: {cv2_ok}, Err: {pil_err})",
            "color": "N/A",
            "freeze": "N/A",
            "metrics": {}
        }

    h, w, c = cv2_img.shape
    b, g, r = cv2.split(cv2_img)
    mean_b, std_b = float(np.mean(b)), float(np.std(b))
    mean_g, std_g = float(np.mean(g)), float(np.std(g))
    mean_r, std_r = float(np.mean(r)), float(np.std(r))

    gray = cv2.cvtColor(cv2_img, cv2.COLOR_BGR2GRAY)
    mean_y = float(np.mean(gray))
    std_y = float(np.std(gray))

    # Entropy
    hist, _ = np.histogram(gray, bins=256, range=(0, 256), density=True)
    hist = hist[hist > 0]
    entropy = -float(np.sum(hist * np.log2(hist)))

    # 2. Camera Freeze / Dead frame check (相机卡死 / 死图)
    freeze_issues = []
    if std_y < 2.0:
        freeze_issues.append(f"画面方差近零(std_y={std_y:.2f})")
    if mean_y < 2.0 and std_y < 2.0:
        freeze_issues.append(f"全黑死图(mean_y={mean_y:.1f})")
    elif mean_y > 252.0 and std_y < 2.0:
        freeze_issues.append(f"全白过曝死图(mean_y={mean_y:.1f})")

    freeze_status = "正常 (无卡死死图)" if not freeze_issues else f"疑似卡死: {'; '.join(freeze_issues)}"

    # 3. Color anomaly check (颜色异常 / 绿屏 / 偏色)
    color_issues = []
    gr_ratio = mean_g / (mean_r + 1e-4)
    gb_ratio = mean_g / (mean_b + 1e-4)
    rg_ratio = mean_r / (mean_g + 1e-4)
    bg_ratio = mean_b / (mean_g + 1e-4)

    if mean_g > 95.0 and gr_ratio > 1.8 and gb_ratio > 1.8:
        color_issues.append(f"绿屏异常 (G严重主导, G/R={gr_ratio:.1f}, G/B={gb_ratio:.1f})")
    elif rg_ratio > 1.6 and bg_ratio > 1.6 and mean_g < 50.0:
        color_issues.append(f"偏粉/偏紫异常 (R/G={rg_ratio:.1f}, B/G={bg_ratio:.1f})")

    if entropy < 1.8 and std_y < 5.0:
        color_issues.append(f"低信息熵平坦图 (Entropy={entropy:.2f} bits)")

    color_status = "正常 (色彩均衡)" if not color_issues else f"颜色异常: {'; '.join(color_issues)}"

    overall = "PASS (正常)"
    if not pil_ok or not cv2_ok:
        overall = "IMAGE_CORRUPTED (花图/损坏)"
    elif freeze_issues or color_issues:
        overall = "QUALITY_SUSPECT (质量存疑)"

    return {
        "file": filename,
        "bytes": file_bytes,
        "resolution": f"{w}x{h}",
        "status": overall,
        "integrity": "正常 (PIL验证通过 / OpenCV完整解码)",
        "freeze": freeze_status,
        "color": color_status,
        "metrics": {
            "mean_rgb": f"R:{mean_r:.1f} / G:{mean_g:.1f} / B:{mean_b:.1f}",
            "std_rgb": f"R:{std_r:.1f} / G:{std_g:.1f} / B:{std_b:.1f}",
            "mean_y": round(mean_y, 1),
            "std_y": round(std_y, 1),
            "entropy": round(entropy, 2),
            "gr_ratio": round(gr_ratio, 2),
            "gb_ratio": round(gb_ratio, 2)
        }
    }


def main():
    parser = argparse.ArgumentParser(description="Detailed photo inspection report")
    parser.add_argument("target_dir", nargs="?", default=None, help="Target run directory or captures directory")
    args = parser.parse_args()

    target_dir = args.target_dir
    if not target_dir:
        # Default to latest run in test_output
        runs = sorted(glob.glob(os.path.join("test_output", "run_*")))
        if not runs:
            # Check main repo test_output
            runs = sorted(glob.glob(os.path.join("D:", "mingjw1", "my-camera", "test_output", "run_*")))
        if not runs:
            print("No test runs found in test_output/!")
            sys.exit(1)
        target_dir = runs[-1]

    # Locate captures
    captures_dir = os.path.join(target_dir, "captures") if os.path.isdir(os.path.join(target_dir, "captures")) else target_dir
    photos = sorted(glob.glob(os.path.join(captures_dir, "*.jpg")))

    if not photos:
        print(f"No JPG photos found in {captures_dir}")
        sys.exit(1)

    print("=" * 90)
    print(f"  MyCamera 拍照结果专项质检报告 (包含颜色异常、花图、相机卡死专项判定)")
    print(f"  检查目录: {captures_dir}")
    print(f"  图片数量: {len(photos)}")
    print("=" * 90)

    results = []
    for p in photos:
        res = analyze_photo(p)
        results.append(res)
        m = res.get("metrics", {})
        print(f"\n【照片】: {res['file']}")
        print(f"  ├─ 分辨率: {res.get('resolution', 'N/A')} ({res['bytes']} 字节)")
        print(f"  ├─ 整体判定: {res['status']}")
        print(f"  ├─ ① 花图/损坏检查: {res['integrity']}")
        print(f"  ├─ ② 相机卡死检查:   {res['freeze']} (亮度Y={m.get('mean_y')}, 波动std={m.get('std_y')})")
        print(f"  ├─ ③ 颜色异常检查:   {res['color']}")
        print(f"  └─ 详细色彩指标:     均值=[{m.get('mean_rgb')}], 波动=[{m.get('std_rgb')}], 熵={m.get('entropy')} bits")

    print("\n" + "=" * 90)
    print("  质检汇总统计")
    print("=" * 90)
    pass_cnt = sum(1 for r in results if "PASS" in r["status"])
    corrupt_cnt = sum(1 for r in results if "CORRUPTED" in r["status"])
    suspect_cnt = sum(1 for r in results if "SUSPECT" in r["status"])
    print(f"  总检查图片数:      {len(results)}")
    print(f"  - 正常通过 (PASS):     {pass_cnt}")
    print(f"  - 花图损坏 (CORRUPTED): {corrupt_cnt}")
    print(f"  - 质量存疑 (SUSPECT):   {suspect_cnt}")
    print("=" * 90)


if __name__ == "__main__":
    main()
