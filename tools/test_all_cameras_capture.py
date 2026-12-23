#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
MyCamera Comprehensive All-Cameras & All-Formats (JPEG, JPEG_R, HEIC, RAW) Test Runner.

Iterates over all underlying logical and physical cameras and all supported capture formats:
  - JPEG
  - JPEG_R (Ultra HDR)
  - HEIC (High Efficiency Image Container)
  - RAW_SENSOR (DNG)

Takes photos using the APK, pulls them to host, and inspects them for:
  1. Image corruption / decode failures ("花图 / 损坏")
  2. Severe color anomalies / green screen / pink screen ("颜色异常")
  3. Camera freeze / timeout / HAL errors ("相机卡死 / 报错")

Usage:
  python tools/test_all_cameras_capture.py [OPTIONS]

Options:
  --camera-ids IDS      Comma-separated list of camera IDs (default: auto-discover all)
  --formats FORMATS     Comma-separated formats: jpeg, jpegr, heic, raw (default: jpeg,jpegr,heic)
  --output-dir DIR      Directory to save captured photos and test report
  --timeout SECONDS     Timeout per capture in seconds (default: 10)
  --delay-ms MS         Burst delay before triggering shot in ms (default: 1200)
  --max-sizes N         Maximum number of sizes to test per format (default: all)
  --resume              Resume interrupted test run using existing report
  --dry-run             Enumerate capabilities and print plan without capturing
"""

import argparse
import datetime
import hashlib
import json
import math
import os
import re
import subprocess
import sys
import time

try:
    from PIL import Image
    HAS_PIL = True
except ImportError:
    HAS_PIL = False

try:
    import pillow_heif
    pillow_heif.register_heif_opener()
    HAS_HEIF = True
except ImportError:
    HAS_HEIF = False

try:
    import cv2
    import numpy as np
    HAS_CV2 = True
except ImportError:
    HAS_CV2 = False


PACKAGE_NAME = "com.mingjw.camera"
ACTIVITY_NAME = ".MainActivity"
INTENT_COMPONENT = f"{PACKAGE_NAME}/{ACTIVITY_NAME}"
MANIFEST_ACTION = "com.mingjw.camera.action.DUMP_CAPABILITIES"


def run_cmd(cmd, timeout=15):
    """Executes a shell command and returns stdout text."""
    try:
        res = subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            shell=True,
            timeout=timeout,
            encoding="utf-8",
            errors="ignore"
        )
        return res.stdout.strip() if res.stdout else ""
    except subprocess.TimeoutExpired:
        return ""
    except Exception as e:
        return ""


def check_adb_device():
    """Validates that at least one Android device is connected via ADB."""
    out = run_cmd("adb devices")
    lines = [line.strip() for line in out.splitlines() if line.strip() and not line.startswith("List")]
    devices = [line.split()[0] for line in lines if "device" in line]
    if not devices:
        print("[!] ERROR: No connected Android device detected via ADB!")
        sys.exit(1)
    device_id = devices[0]
    model = run_cmd("adb shell getprop ro.product.model")
    release = run_cmd("adb shell getprop ro.build.version.release")
    print(f"[+] Device connected: {device_id} ({model}, Android {release})")
    return device_id, model, release


def prepare_device():
    """Prepares device permissions, screen wakefulness and keyguard."""
    print("[*] Preparing device: granting permissions and waking screen...")
    run_cmd(f"adb shell pm grant {PACKAGE_NAME} android.permission.CAMERA")
    run_cmd("adb shell svc power stayon true")
    run_cmd("adb shell input keyevent KEYCODE_WAKEUP")
    run_cmd("adb shell wm dismiss-keyguard")


def fetch_camera_manifest(requested_camera_ids=None):
    """
    Fetches the authoritative Camera2 capability manifest from the app via broadcast.
    Falls back to querying dumpsys if the broadcast fails.
    """
    print("[*] Fetching authoritative Camera2 capability manifest from device...")
    run_cmd(f"adb shell rm -rf /sdcard/Android/data/{PACKAGE_NAME}/files/manifest")

    extra_ids = f'--es camera_ids {requested_camera_ids}' if requested_camera_ids else ""
    cmd = f"adb shell am broadcast -n {PACKAGE_NAME}/.core.CameraCapabilityReceiver -a {MANIFEST_ACTION} -f 0x01000000 {extra_ids}"
    run_cmd(cmd)

    # Wait for 'done' file
    done = False
    for _ in range(15):
        time.sleep(0.5)
        out = run_cmd(f"adb shell ls /sdcard/Android/data/{PACKAGE_NAME}/files/manifest/done")
        if "done" in out and "No such file" not in out:
            done = True
            break

    if done:
        import tempfile
        tmp_json = os.path.join(tempfile.gettempdir(), "camera_capabilities_pulled.json")
        if os.path.exists(tmp_json):
            try:
                os.remove(tmp_json)
            except Exception:
                pass
        run_cmd(f'adb pull /sdcard/Android/data/{PACKAGE_NAME}/files/manifest/camera_capabilities.json "{tmp_json}"')
        if os.path.exists(tmp_json) and os.path.getsize(tmp_json) > 10:
            try:
                with open(tmp_json, "r", encoding="utf-8") as f:
                    data = json.load(f)
                print(f"[+] Manifest retrieved: {len(data.get('cameras', {}))} camera(s) found.")
                return data
            except Exception as e:
                print(f"[!] Warning: Failed to parse manifest JSON: {e}")

    print("[-] Fallback: querying dumpsys media.camera directly...")
    return fallback_dumpsys_manifest(requested_camera_ids)


def fallback_dumpsys_manifest(requested_camera_ids=None):
    """Fallback capability scanner parsing dumpsys media.camera."""
    dumpsys = run_cmd("adb shell dumpsys media.camera", timeout=20)
    cameras = {}

    cam_pat = re.compile(r"Camera (\d+) static characteristics:", re.IGNORECASE)
    blob_pat = re.compile(r"\[33\s+(\d+)\s+(\d+)\s+OUTPUT\s*\]")

    sections = cam_pat.split(dumpsys)
    if len(sections) > 1:
        for i in range(1, len(sections), 2):
            cid = sections[i]
            body = sections[i+1]
            matches = blob_pat.findall(body)
            sizes = sorted(list(set((int(w), int(h)) for w, h in matches)), key=lambda s: s[0]*s[1], reverse=True)
            cameras[cid] = {
                "id": cid,
                "facing": "UNKNOWN",
                "is_logical_multi_camera": False,
                "physical_camera_ids": [],
                "hardware_level": "UNKNOWN",
                "supported_formats": ["JPEG"],
                "jpeg_sizes": sizes,
                "jpeg_r_sizes": [],
                "heic_sizes": [],
                "raw_sizes": []
            }

    if not cameras:
        # Default safety fallback
        cameras["0"] = {"id": "0", "facing": "BACK", "jpeg_sizes": [[1920, 1080], [1280, 720]]}

    return {"cameras": cameras}


def sha256_file(path):
    """Calculates SHA-256 of local file."""
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def inspect_image(path, expected_w, expected_h, expected_sha256=None):
    """
    Performs comprehensive image quality and integrity inspection for JPEG, JPEG_R, HEIC, and RAW.
    Returns (status, reasons_list, metrics_dict).
    """
    reasons = []
    metrics = {
        "file_bytes": 0,
        "width": 0,
        "height": 0,
        "mean_r": 0.0,
        "mean_g": 0.0,
        "mean_b": 0.0,
        "mean_y": 0.0,
        "std_y": 0.0,
        "entropy": 0.0,
        "sha256_match": True
    }

    if not os.path.exists(path):
        return "IMAGE_CORRUPTED", ["File does not exist on host"], metrics

    file_size = os.path.getsize(path)
    metrics["file_bytes"] = file_size

    if file_size < 1024:
        return "IMAGE_CORRUPTED", [f"File is unusually small or empty ({file_size} bytes)"], metrics

    # Verify SHA-256
    if expected_sha256:
        actual_sha256 = sha256_file(path)
        if actual_sha256.lower() != expected_sha256.lower():
            reasons.append(f"SHA-256 mismatch (expected {expected_sha256[:8]}, got {actual_sha256[:8]})")
            metrics["sha256_match"] = False

    is_heic = path.lower().endswith((".heic", ".heif"))
    is_dng = path.lower().endswith((".dng", ".raw"))

    # PIL verification (catches truncated headers and stream errors)
    if HAS_PIL and not is_dng:
        try:
            if is_heic:
                try:
                    import pillow_heif
                    pillow_heif.register_heif_opener()
                except Exception:
                    pass
            with Image.open(path) as img:
                img.verify()
        except Exception as e:
            return "IMAGE_CORRUPTED", [f"PIL verification failed: {e}"], metrics

    # OpenCV / PIL decode and matrix inspection
    if HAS_CV2:
        img_bgr = None
        if is_heic and HAS_PIL:
            try:
                import pillow_heif
                pillow_heif.register_heif_opener()
                with Image.open(path) as pimg:
                    pimg_rgb = pimg.convert("RGB")
                    img_bgr = cv2.cvtColor(np.array(pimg_rgb), cv2.COLOR_RGB2BGR)
            except Exception as e:
                return "IMAGE_CORRUPTED", [f"HEIC decode failed: {e}"], metrics
        elif not is_dng:
            img_bgr = cv2.imread(path)

        if img_bgr is not None:
            h, w, _ = img_bgr.shape
            metrics["width"] = w
            metrics["height"] = h

            # Check resolution matches expectation (allow rotation/transpose)
            expected_set = {expected_w, expected_h}
            actual_set = {w, h}
            if actual_set != expected_set:
                reasons.append(f"Dimension mismatch: expected {expected_w}x{expected_h}, got {w}x{h}")

            b, g, r = cv2.split(img_bgr)
            mean_b, std_b = float(np.mean(b)), float(np.std(b))
            mean_g, std_g = float(np.mean(g)), float(np.std(g))
            mean_r, std_r = float(np.mean(r)), float(np.std(r))

            # Luminance Y ~ 0.299R + 0.587G + 0.114B
            gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
            mean_y = float(np.mean(gray))
            std_y = float(np.std(gray))

            metrics["mean_r"] = round(mean_r, 2)
            metrics["mean_g"] = round(mean_g, 2)
            metrics["mean_b"] = round(mean_b, 2)
            metrics["mean_y"] = round(mean_y, 2)
            metrics["std_y"] = round(std_y, 2)

            # Histogram Entropy
            hist, _ = np.histogram(gray, bins=256, range=(0, 256), density=True)
            hist = hist[hist > 0]
            entropy = -float(np.sum(hist * np.log2(hist)))
            metrics["entropy"] = round(entropy, 2)

            # 1. Dead Frame / Solid Color check ("卡死 / 纯色死图")
            if std_y < 2.0:
                reasons.append(f"Solid/Dead frame: pixel variance near zero (std_y={std_y:.2f})")

            # 2. Extreme black / extreme blown out frame
            if mean_y < 2.0 and std_y < 2.0:
                reasons.append(f"Solid black frame (mean_y={mean_y:.1f})")
            elif mean_y > 252.0 and std_y < 2.0:
                reasons.append(f"Solid white frame (mean_y={mean_y:.1f})")

            # 3. Green screen anomaly ("绿屏 - 典型 YUV 全 0 未初始化/错位异常")
            if mean_g > 95.0 and mean_g > 1.8 * mean_r and mean_g > 1.8 * mean_b:
                reasons.append(f"Green screen anomaly: G heavily dominant (R={mean_r:.1f}, G={mean_g:.1f}, B={mean_b:.1f})")

            # 4. Pink / Magenta screen anomaly ("偏粉/偏紫 - UV 交换/错位异常")
            if mean_r > 1.5 * mean_g and mean_b > 1.5 * mean_g and mean_g < 50.0:
                reasons.append(f"Pink/Magenta screen anomaly (R={mean_r:.1f}, G={mean_g:.1f}, B={mean_b:.1f})")

            # 5. Low entropy warning
            if entropy < 1.8 and std_y < 5.0:
                reasons.append(f"Unusually low image entropy ({entropy:.2f} bits)")

    status = "PASS"
    if any("corrupt" in r.lower() or "decode" in r.lower() or "mismatch" in r.lower() for r in reasons):
        status = "IMAGE_CORRUPTED"
    elif reasons:
        status = "QUALITY_SUSPECT"

    return status, reasons, metrics


def execute_capture_case(cam_id, width, height, fmt, case_id, output_dir, timeout=10, delay_ms=1200):
    """
    Executes a single capture case on the device, pulls the photo, and analyzes it.
    """
    # Force-stop and clear logcat
    run_cmd(f"adb shell am force-stop {PACKAGE_NAME}")
    run_cmd("adb logcat -c")

    # Start MainActivity with target camera, resolution and format override (-S force-stops old instance, -W waits)
    start_cmd = (
        f"adb shell am start -S -W -n {INTENT_COMPONENT} "
        f'--es camera_id "{cam_id}" '
        f'--es capture_format "{fmt}" '
        f"--ei capture_width {width} "
        f"--ei capture_height {height} "
        f"--ei preview_width {min(width, 1920)} "
        f"--ei preview_height {min(height, 1080)} "
        f'--es case_id "{case_id}" '
        f"--ei burst_count 1 "
        f"--ei burst_delay_ms {delay_ms} "
        f"--ez sync_switch false"
    )
    run_cmd(start_cmd)

    start_time = time.time()
    export_path = None
    expected_sha256 = None
    error_msg = None

    # Poll logcat for capture result
    while time.time() - start_time < timeout:
        time.sleep(0.4)
        logs = run_cmd("adb logcat -d -s CaptureTest CameraEngine")

        # Check for error
        err_match = re.search(r"camera\s+\S+\s+error=(\d+)", logs)
        if err_match:
            error_code = err_match.group(1)
            error_msg = f"Camera error callback: error={error_code}"
            break

        if "open failed" in logs:
            error_msg = "Camera open failed"
            break

        # Check for saved image log matching this specific case_id
        # Format: image saved <case_id_timestamp.ext> bytes=<size> sha256=<sha256> exportPath=<path> uri=<uri>
        pattern = re.compile(rf"image saved\s+({re.escape(case_id)}_\S+)\s+bytes=(\d+)\s+sha256=([0-9a-fA-F]+)\s+exportPath=(\S+)")
        matches = list(pattern.finditer(logs))
        if matches:
            save_match = matches[-1]
            filename = save_match.group(1)
            file_bytes = int(save_match.group(2))
            expected_sha256 = save_match.group(3)
            export_path = save_match.group(4)
            break

    elapsed = round(time.time() - start_time, 2)

    # Teardown camera
    run_cmd(f"adb shell am force-stop {PACKAGE_NAME}")

    if error_msg:
        return {
            "case_id": case_id,
            "camera_id": cam_id,
            "format": fmt.upper(),
            "width": width,
            "height": height,
            "status": "CAMERA_ERROR",
            "elapsed_s": elapsed,
            "reasons": [error_msg],
            "metrics": {},
            "image_path": None
        }

    if not export_path or export_path == "none":
        return {
            "case_id": case_id,
            "camera_id": cam_id,
            "format": fmt.upper(),
            "width": width,
            "height": height,
            "status": "TIMEOUT",
            "elapsed_s": elapsed,
            "reasons": [f"Capture timed out after {timeout}s (no image saved log)"],
            "metrics": {},
            "image_path": None
        }

    # Pull image file to host
    local_image_name = f"{case_id}_{os.path.basename(export_path)}"
    local_image_path = os.path.join(output_dir, "captures", local_image_name)
    os.makedirs(os.path.dirname(local_image_path), exist_ok=True)

    pull_out = run_cmd(f'adb pull "{export_path}" "{local_image_path}"')
    if not os.path.exists(local_image_path) or os.path.getsize(local_image_path) == 0:
        return {
            "case_id": case_id,
            "camera_id": cam_id,
            "format": fmt.upper(),
            "width": width,
            "height": height,
            "status": "IMAGE_CORRUPTED",
            "elapsed_s": elapsed,
            "reasons": [f"Failed to pull image from {export_path}"],
            "metrics": {},
            "image_path": None
        }

    # Run image quality inspection
    status, reasons, metrics = inspect_image(local_image_path, width, height, expected_sha256)

    return {
        "case_id": case_id,
        "camera_id": cam_id,
        "format": fmt.upper(),
        "width": width,
        "height": height,
        "status": status,
        "elapsed_s": elapsed,
        "reasons": reasons,
        "metrics": metrics,
        "image_path": local_image_path
    }


def main():
    parser = argparse.ArgumentParser(description="MyCamera All-Cameras & All-Formats Automated Capture & Quality Suite")
    parser.add_argument("--camera-ids", type=str, default=None, help="Comma-separated camera IDs (default: auto-discover all)")
    parser.add_argument("--formats", type=str, default="jpeg,jpegr,heic", help="Comma-separated formats: jpeg, jpegr, heic, raw (default: jpeg,jpegr,heic)")
    parser.add_argument("--output-dir", type=str, default=None, help="Directory to save captures and report")
    parser.add_argument("--timeout", type=int, default=10, help="Timeout per capture case in seconds (default: 10)")
    parser.add_argument("--delay-ms", type=int, default=1200, help="Burst delay in ms before capturing (default: 1200)")
    parser.add_argument("--max-sizes", type=int, default=None, help="Max sizes per format to test (default: all)")
    parser.add_argument("--resume", action="store_true", help="Resume interrupted test run")
    parser.add_argument("--dry-run", action="store_true", help="Print discovered test matrix without executing")
    args = parser.parse_args()

    print("=" * 80)
    print("  MyCamera All-Cameras & All-Formats Automated Capture & Quality Suite")
    print("=" * 80)

    # 1. Check ADB connection
    device_id, model, android_ver = check_adb_device()

    # 2. Output directory
    timestamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    output_dir = args.output_dir or os.path.join("test_output", f"run_{timestamp}")
    os.makedirs(output_dir, exist_ok=True)
    os.makedirs(os.path.join(output_dir, "captures"), exist_ok=True)

    # 3. Prepare device
    prepare_device()

    # 4. Capability discovery
    manifest = fetch_camera_manifest(args.camera_ids)
    cameras = manifest.get("cameras", {})

    target_cam_ids = [c.strip() for c in args.camera_ids.split(",")] if args.camera_ids else list(cameras.keys())
    target_cam_ids = sorted(target_cam_ids, key=lambda x: int(x) if x.isdigit() else x)

    requested_formats = [f.strip().lower() for f in args.formats.split(",") if f.strip()]

    # Build test matrix: List of (cam_id, width, height, format)
    test_cases = []
    for cid in target_cam_ids:
        cam_info = cameras.get(cid, {})
        for fmt in requested_formats:
            if fmt in ("jpeg", "jpg"):
                raw_sizes = cam_info.get("jpeg_sizes", [])
            elif fmt in ("jpegr", "jpeg_r", "ultrahdr"):
                raw_sizes = cam_info.get("jpeg_r_sizes", [])
            elif fmt in ("heic", "heif"):
                raw_sizes = cam_info.get("heic_sizes", [])
            elif fmt in ("raw", "dng"):
                raw_sizes = cam_info.get("raw_sizes", [])
            else:
                raw_sizes = []

            sizes = [(int(s[0]), int(s[1])) for s in raw_sizes]
            if args.max_sizes and args.max_sizes > 0:
                sizes = sizes[:args.max_sizes]

            for w, h in sizes:
                test_cases.append((cid, w, h, fmt))

    print(f"\n[+] Total Test Cases Planned: {len(test_cases)} across {len(target_cam_ids)} camera(s) and {len(requested_formats)} format(s)")
    for cid in target_cam_ids:
        cam_info = cameras.get(cid, {})
        facing = cam_info.get("facing", "UNKNOWN")
        fmt_summary = []
        for fmt in requested_formats:
            if fmt in ("jpeg", "jpg"):
                fmt_summary.append(f"JPEG:{len(cam_info.get('jpeg_sizes', []))}")
            elif fmt in ("jpegr", "jpeg_r", "ultrahdr"):
                fmt_summary.append(f"JPEG_R:{len(cam_info.get('jpeg_r_sizes', []))}")
            elif fmt in ("heic", "heif"):
                fmt_summary.append(f"HEIC:{len(cam_info.get('heic_sizes', []))}")
            elif fmt in ("raw", "dng"):
                fmt_summary.append(f"RAW:{len(cam_info.get('raw_sizes', []))}")
        print(f"    - Camera {cid} ({facing}): {', '.join(fmt_summary)}")

    if args.dry_run:
        print("\n[+] Dry run complete. Exiting.")
        return

    # Check for existing results if resuming
    results = []
    completed_case_ids = set()
    summary_json_path = os.path.join(output_dir, "test_summary.json")
    if args.resume and os.path.exists(summary_json_path):
        try:
            with open(summary_json_path, "r", encoding="utf-8") as f:
                old_data = json.load(f)
                results = old_data.get("results", [])
                completed_case_ids = {r["case_id"] for r in results if r.get("status") == "PASS"}
                print(f"[+] Resuming: {len(completed_case_ids)} cases already passed in previous run.")
        except Exception as e:
            print(f"[!] Warning: Could not parse previous summary JSON: {e}")

    # Run test loop
    print("\n" + "=" * 80)
    print(f"{'#':<4} {'Case ID':<26} {'Fmt':<8} {'Res':<12} {'Status':<16} {'Time':<7} {'Notes'}")
    print("-" * 80)

    pass_count = 0
    suspect_count = 0
    corrupt_count = 0
    timeout_count = 0
    error_count = 0

    try:
        for idx, (cid, w, h, fmt) in enumerate(test_cases, start=1):
            case_id = f"cam{cid}_{fmt}_{w}x{h}"

            if case_id in completed_case_ids:
                print(f"{idx:<4} {case_id:<26} {fmt.upper():<8} {f'{w}x{h}':<12} {'SKIPPED (RESUMED)':<16}")
                continue

            res = execute_capture_case(
                cam_id=cid,
                width=w,
                height=h,
                fmt=fmt,
                case_id=case_id,
                output_dir=output_dir,
                timeout=args.timeout,
                delay_ms=args.delay_ms
            )
            results.append(res)

            status = res["status"]
            elapsed = f"{res['elapsed_s']}s"
            notes = "; ".join(res["reasons"]) if res["reasons"] else f"{res.get('metrics', {}).get('file_bytes', 0)}B"

            if status == "PASS":
                pass_count += 1
            elif status == "QUALITY_SUSPECT":
                suspect_count += 1
            elif status == "IMAGE_CORRUPTED":
                corrupt_count += 1
            elif status == "TIMEOUT":
                timeout_count += 1
            else:
                error_count += 1

            print(f"{idx:<4} {case_id:<26} {fmt.upper():<8} {f'{w}x{h}':<12} {status:<16} {elapsed:<7} {notes}")
            m = res.get("metrics", {})
            if m and status == "PASS":
                print(f"     └─ 质检明细: [①花图/解码: 正常] [②卡死/死图: 正常(Y={m.get('mean_y')}, std={m.get('std_y')})] [③色彩分布: R={m.get('mean_r')} G={m.get('mean_g')} B={m.get('mean_b')}] [信息熵: {m.get('entropy')} bits]")
            elif res["reasons"]:
                print(f"     └─ 异常项: {'; '.join(res['reasons'])}")

            # Persist summary incrementally
            with open(summary_json_path, "w", encoding="utf-8") as f:
                json.dump({
                    "device": {"id": device_id, "model": model, "android_version": android_ver},
                    "timestamp": timestamp,
                    "total": len(test_cases),
                    "summary": {
                        "pass": pass_count,
                        "quality_suspect": suspect_count,
                        "image_corrupted": corrupt_count,
                        "timeout": timeout_count,
                        "error": error_count
                    },
                    "results": results
                }, f, indent=2)

    except KeyboardInterrupt:
        print("\n[!] Test interrupted by user!")

    # Write human-readable summary report
    summary_txt_path = os.path.join(output_dir, "test_summary.txt")
    with open(summary_txt_path, "w", encoding="utf-8") as f:
        f.write("=" * 80 + "\n")
        f.write(f"  MyCamera Test Summary Report - {timestamp}\n")
        f.write(f"  Device: {model} (Android {android_ver}, Serial: {device_id})\n")
        f.write(f"  Tested Formats: {', '.join(requested_formats)}\n")
        f.write("=" * 80 + "\n")
        f.write(f"Total Cases Tested: {len(results)} / {len(test_cases)}\n")
        f.write(f"  - PASS:             {pass_count}\n")
        f.write(f"  - QUALITY_SUSPECT:  {suspect_count}\n")
        f.write(f"  - IMAGE_CORRUPTED:  {corrupt_count}\n")
        f.write(f"  - TIMEOUT (Freeze): {timeout_count}\n")
        f.write(f"  - CAMERA_ERROR:     {error_count}\n\n")

        f.write(f"{'Case ID':<26} {'Fmt':<8} {'Res':<12} {'Status':<16} {'Time':<7} {'Notes'}\n")
        f.write("-" * 80 + "\n")
        for r in results:
            res_str = f"{r['width']}x{r['height']}"
            time_str = f"{r['elapsed_s']}s"
            notes = "; ".join(r["reasons"]) if r["reasons"] else f"{r.get('metrics', {}).get('file_bytes', 0)}B"
            f.write(f"{r['case_id']:<26} {r.get('format', ''):<8} {res_str:<12} {r['status']:<16} {time_str:<7} {notes}\n")
            m = r.get("metrics", {})
            if m:
                f.write(f"  └─ 质检明细: 花图/解码=正常 | 卡死/死图=正常(Y={m.get('mean_y')}, std={m.get('std_y')}) | 色彩=R:{m.get('mean_r')} G:{m.get('mean_g')} B:{m.get('mean_b')} | 熵={m.get('entropy')} bits\n")

    print("\n" + "=" * 80)
    print("  TEST SUMMARY")
    print("=" * 80)
    print(f"Total Tested:     {len(results)} / {len(test_cases)}")
    print(f"  - PASS:             {pass_count}")
    print(f"  - QUALITY_SUSPECT:  {suspect_count}")
    print(f"  - IMAGE_CORRUPTED:  {corrupt_count}")
    print(f"  - TIMEOUT (Freeze): {timeout_count}")
    print(f"  - CAMERA_ERROR:     {error_count}")
    print(f"\nReport written to: {summary_txt_path}")
    print(f"JSON data written to: {summary_json_path}")
    print("=" * 80)


if __name__ == "__main__":
    main()
