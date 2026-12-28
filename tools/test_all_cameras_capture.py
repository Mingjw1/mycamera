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
import struct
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


TARGET_DEVICE_ID = None


def run_cmd(cmd, timeout=15):
    """Executes a shell command and returns stdout text."""
    global TARGET_DEVICE_ID
    if TARGET_DEVICE_ID and cmd.startswith("adb "):
        cmd = cmd.replace("adb ", f"adb -s {TARGET_DEVICE_ID} ", 1)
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
    global TARGET_DEVICE_ID
    out = run_cmd("adb devices")
    lines = [line.strip() for line in out.splitlines() if line.strip() and not line.startswith("List")]
    devices = [line.split()[0] for line in lines if "device" in line]
    if not devices:
        print("[!] ERROR: No connected Android device detected via ADB!")
        sys.exit(1)
    device_id = devices[0]
    TARGET_DEVICE_ID = device_id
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


def inspect_raw_buffer(path, expected_w, expected_h, filename=None):
    """
    Validates a Camera2 RAW_SENSOR / Bayer buffer with row-stride handling and CFA decomposition.
    Returns (status, reasons, metrics).
    """
    reasons = []
    metrics = {
        "width": expected_w,
        "height": expected_h,
        "file_bytes": 0,
        "mean_y": 0.0,
        "std_y": 0.0,
        "mean_r": 0.0,
        "mean_g": 0.0,
        "mean_b": 0.0,
        "raw_min": 0,
        "raw_max": 0,
        "entropy": 0.0
    }

    if not os.path.exists(path):
        return "IMAGE_CORRUPTED", ["File does not exist on host"], metrics

    file_size = os.path.getsize(path)
    metrics["file_bytes"] = file_size

    name = filename or os.path.basename(path)

    stride_m = re.search(r"stride(\d+)", name, re.IGNORECASE)
    cfa_m = re.search(r"_(RGGB|BGGR|GRBG|GBRG|RGB|MONO|BAYER)_", name, re.IGNORECASE)
    res_m = re.search(r"(\d+)x(\d+)", name)

    if (not expected_w or not expected_h) and res_m:
        expected_w = int(res_m.group(1))
        expected_h = int(res_m.group(2))
        metrics["width"] = expected_w
        metrics["height"] = expected_h

    if not expected_w or not expected_h:
        return "IMAGE_CORRUPTED", ["RAW inspection requires valid width and height"], metrics

    row_data_size = expected_w * 2

    if stride_m:
        row_stride = int(stride_m.group(1))
    elif expected_h > 0 and file_size % expected_h == 0 and (file_size // expected_h) >= row_data_size:
        row_stride = file_size // expected_h
    else:
        row_stride = row_data_size

    metrics["row_stride"] = row_stride
    cfa = cfa_m.group(1).upper() if cfa_m else "RGGB"
    metrics["cfa"] = cfa

    min_expected_size = (expected_h - 1) * row_stride + row_data_size
    if file_size < min_expected_size:
        reasons.append(
            f"RAW buffer truncated: expected at least {min_expected_size} bytes "
            f"(stride={row_stride}, h={expected_h}), got {file_size}"
        )
        return "IMAGE_CORRUPTED", reasons, metrics

    try:
        raw_bytes = np.fromfile(path, dtype=np.uint8)
        if row_stride == row_data_size:
            raw_pixels = np.frombuffer(raw_bytes[:expected_w * expected_h * 2], dtype=np.uint16).reshape((expected_h, expected_w))
        else:
            rows = []
            for r in range(expected_h):
                s = r * row_stride
                e = s + row_data_size
                if e > len(raw_bytes):
                    reasons.append(f"RAW buffer prematurely truncated at row {r}")
                    return "IMAGE_CORRUPTED", reasons, metrics
                rows.append(raw_bytes[s:e])
            raw_pixels = np.frombuffer(b"".join(rows), dtype=np.uint16).reshape((expected_h, expected_w))

        p_min = int(np.min(raw_pixels))
        p_max = int(np.max(raw_pixels))
        p_mean = float(np.mean(raw_pixels))
        p_std = float(np.std(raw_pixels))

        metrics["mean_y"] = round(p_mean, 2)
        metrics["std_y"] = round(p_std, 2)
        metrics["raw_min"] = p_min
        metrics["raw_max"] = p_max

        if p_max == 0:
            reasons.append("Dead RAW buffer: all pixels are zero (min=0, max=0)")
        elif p_std < 2.0:
            reasons.append(f"Solid/Dead RAW frame: pixel variance near zero (std={p_std:.2f})")

        if cfa == "BGGR":
            ch_b, ch_gb, ch_gr, ch_r = raw_pixels[0::2, 0::2], raw_pixels[0::2, 1::2], raw_pixels[1::2, 0::2], raw_pixels[1::2, 1::2]
        elif cfa == "GRBG":
            ch_gr, ch_r, ch_b, ch_gb = raw_pixels[0::2, 0::2], raw_pixels[0::2, 1::2], raw_pixels[1::2, 0::2], raw_pixels[1::2, 1::2]
        elif cfa == "GBRG":
            ch_gb, ch_b, ch_r, ch_gr = raw_pixels[0::2, 0::2], raw_pixels[0::2, 1::2], raw_pixels[1::2, 0::2], raw_pixels[1::2, 1::2]
        elif cfa in ("MONO", "RGB"):
            ch_r = ch_gr = ch_gb = ch_b = raw_pixels
        else:  # RGGB / BAYER
            ch_r, ch_gr, ch_gb, ch_b = raw_pixels[0::2, 0::2], raw_pixels[0::2, 1::2], raw_pixels[1::2, 0::2], raw_pixels[1::2, 1::2]

        metrics["mean_r"] = round(float(np.mean(ch_r)), 2)
        metrics["mean_g"] = round(float((np.mean(ch_gr) + np.mean(ch_gb)) / 2.0), 2)
        metrics["mean_b"] = round(float(np.mean(ch_b)), 2)

        if p_max > p_min:
            norm_8bit = np.clip((raw_pixels - p_min) * (255.0 / (p_max - p_min)), 0, 255).astype(np.uint8)
            hist, _ = np.histogram(norm_8bit, bins=256, range=(0, 256), density=True)
            hist = hist[hist > 0]
            metrics["entropy"] = round(-float(np.sum(hist * np.log2(hist))), 2)

    except Exception as e:
        return "IMAGE_CORRUPTED", [f"RAW inspection error: {e}"], metrics

    status = "PASS"
    if any("corrupt" in r.lower() or "truncated" in r.lower() or "mismatch" in r.lower() for r in reasons):
        status = "IMAGE_CORRUPTED"
    elif reasons:
        status = "QUALITY_SUSPECT"

    return status, reasons, metrics


def inspect_dng_file(path, expected_w, expected_h, expected_sha256=None):
    """
    Validates a DNG (TIFF-based) container image.
    Verifies TIFF magic (II*\0 or MM\0*), IFD structure, DNGVersion tag, and RAW payload quality.
    Returns (status, reasons, metrics).
    """
    reasons = []
    metrics = {
        "width": expected_w,
        "height": expected_h,
        "file_bytes": 0,
        "mean_y": 0.0,
        "std_y": 0.0,
        "mean_r": 0.0,
        "mean_g": 0.0,
        "mean_b": 0.0,
        "raw_min": 0,
        "raw_max": 0,
        "entropy": 0.0,
        "format": "DNG"
    }

    if not os.path.exists(path):
        return "IMAGE_CORRUPTED", ["File does not exist on host"], metrics

    file_size = os.path.getsize(path)
    metrics["file_bytes"] = file_size

    if file_size < 16:
        return "IMAGE_CORRUPTED", [f"DNG file too small ({file_size} bytes)"], metrics

    # 1. Strict TIFF container magic check
    with open(path, "rb") as f:
        header = f.read(8)

    if len(header) < 8 or header[:4] not in (b"II\x2a\x00", b"MM\x00\x2a"):
        return "IMAGE_CORRUPTED", [f"Invalid DNG/TIFF container magic: {header[:4].hex()}"], metrics

    is_le = header[:2] == b"II"
    endian = "<" if is_le else ">"
    ifd_offset = struct.unpack(f"{endian}I", header[4:8])[0]

    if ifd_offset < 8 or ifd_offset >= file_size:
        return "IMAGE_CORRUPTED", [f"Invalid TIFF IFD0 offset: {ifd_offset} (file_size={file_size})"], metrics

    # 2. Structural parsing of IFD tags
    def parse_ifd(offset):
        tags = {}
        with open(path, "rb") as f:
            f.seek(offset)
            cnt_bytes = f.read(2)
            if len(cnt_bytes) < 2:
                return None
            num_tags = struct.unpack(f"{endian}H", cnt_bytes)[0]
            for _ in range(num_tags):
                entry = f.read(12)
                if len(entry) < 12:
                    break
                t_id, t_type, count, val_bytes = struct.unpack(f"{endian}HHI4s", entry)
                tags[t_id] = (t_type, count, val_bytes)
        return tags

    ifd0_tags = parse_ifd(ifd_offset)
    if not ifd0_tags:
        return "IMAGE_CORRUPTED", ["Failed to parse IFD0 tags in DNG"], metrics

    def read_tag_full(tags, tag_id):
        if not tags or tag_id not in tags:
            return None
        t_type, count, val_bytes = tags[tag_id]
        type_sizes = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 7: 1, 9: 4, 10: 8}
        unit_size = type_sizes.get(t_type, 1)
        total_size = count * unit_size

        if total_size <= 4:
            raw_val = val_bytes[:total_size]
        else:
            offset = struct.unpack(f"{endian}I", val_bytes)[0]
            if offset + total_size > file_size:
                return None
            with open(path, "rb") as f:
                f.seek(offset)
                raw_val = f.read(total_size)

        if t_type == 2:  # ASCII
            return raw_val.decode("latin1", errors="replace").rstrip("\x00")
        elif t_type == 3:  # SHORT
            vals = [struct.unpack(f"{endian}H", raw_val[i*2:(i+1)*2])[0] for i in range(count)]
            return vals[0] if count == 1 else vals
        elif t_type == 4:  # LONG
            vals = [struct.unpack(f"{endian}I", raw_val[i*4:(i+1)*4])[0] for i in range(count)]
            return vals[0] if count == 1 else vals
        elif t_type == 1:  # BYTE
            return list(raw_val)
        return raw_val

    # Check for SubIFD
    subifds_entry = ifd0_tags.get(330)
    raw_ifd_tags = ifd0_tags
    if subifds_entry:
        subifd_offset = read_tag_full(ifd0_tags, 330)
        if isinstance(subifd_offset, list) and len(subifd_offset) > 0:
            subifd_offset = subifd_offset[0]
        if isinstance(subifd_offset, int) and subifd_offset > 0:
            parsed_sub = parse_ifd(subifd_offset)
            if parsed_sub:
                raw_ifd_tags = parsed_sub

    # 3. Mandatory DNG metadata validation (Adobe DNG Specification)
    # Tag 50706: DNGVersion (4 bytes)
    dng_version = read_tag_full(ifd0_tags, 50706) or read_tag_full(raw_ifd_tags, 50706)
    if not dng_version or not isinstance(dng_version, list) or len(dng_version) != 4:
        return "IMAGE_CORRUPTED", ["Non-DNG container: missing or malformed required DNGVersion tag (50706)"], metrics
    metrics["dng_version"] = ".".join(str(b) for b in dng_version)

    # Tag 50707: DNGBackwardVersion (4 bytes)
    dng_backward = read_tag_full(ifd0_tags, 50707) or read_tag_full(raw_ifd_tags, 50707)
    if not dng_backward or not isinstance(dng_backward, list) or len(dng_backward) != 4:
        return "IMAGE_CORRUPTED", ["Non-DNG container: missing required DNGBackwardVersion tag (50707)"], metrics

    # Tag 50708: UniqueCameraModel (non-empty ASCII)
    camera_model = read_tag_full(ifd0_tags, 50708) or read_tag_full(raw_ifd_tags, 50708)
    if not camera_model or not isinstance(camera_model, str) or len(camera_model.strip()) == 0:
        return "IMAGE_CORRUPTED", ["Non-DNG container: missing required UniqueCameraModel tag (50708)"], metrics
    metrics["camera_model"] = camera_model.strip()

    # 4. Enforce PhotometricInterpretation (CFA: 32803 or LinearRaw: 34892)
    photo_interp = read_tag_full(raw_ifd_tags, 262) or read_tag_full(ifd0_tags, 262)
    metrics["photometric_interpretation"] = photo_interp
    if photo_interp not in (32803, 34892):
        return "IMAGE_CORRUPTED", [
            f"Non-RAW DNG: PhotometricInterpretation is {photo_interp}, expected CFA (32803) or LinearRaw (34892)"
        ], metrics

    # When CFA: verify CFARepeatPatternDim (33421) and CFAPattern (33422)
    if photo_interp == 32803:
        cfa_dim = read_tag_full(raw_ifd_tags, 33421) or read_tag_full(ifd0_tags, 33421)
        cfa_pat = read_tag_full(raw_ifd_tags, 33422) or read_tag_full(ifd0_tags, 33422)
        if not cfa_dim or not cfa_pat:
            return "IMAGE_CORRUPTED", ["Incomplete CFA DNG: missing required CFARepeatPatternDim (33421) or CFAPattern (33422) tags"], metrics

    # 5. Check dimensions (Mandatory ImageWidth 256 & ImageLength 257)
    dng_w = read_tag_full(raw_ifd_tags, 256) or read_tag_full(ifd0_tags, 256) or 0
    dng_h = read_tag_full(raw_ifd_tags, 257) or read_tag_full(ifd0_tags, 257) or 0
    if not dng_w or not dng_h or dng_w <= 0 or dng_h <= 0:
        return "IMAGE_CORRUPTED", [
            "Incomplete DNG: missing or invalid ImageWidth (256) or ImageLength (257) tags"
        ], metrics

    metrics["width"] = dng_w
    metrics["height"] = dng_h
    expected_set = {expected_w, expected_h}
    actual_set = {dng_w, dng_h}
    if expected_w > 0 and expected_h > 0 and actual_set != expected_set:
        reasons.append(f"Dimension mismatch in DNG: expected {expected_w}x{expected_h}, got {dng_w}x{dng_h}")
        return "IMAGE_CORRUPTED", reasons, metrics

    # 6. Check StripOffsets / StripByteCounts or TileOffsets / TileByteCounts and payload
    offsets = read_tag_full(raw_ifd_tags, 273)  # StripOffsets
    byte_counts = read_tag_full(raw_ifd_tags, 279)  # StripByteCounts

    if not offsets or not byte_counts:
        offsets = read_tag_full(raw_ifd_tags, 324)  # TileOffsets
        byte_counts = read_tag_full(raw_ifd_tags, 325)  # TileByteCounts

    if not offsets or not byte_counts:
        return "IMAGE_CORRUPTED", [
            "Incomplete DNG: missing required StripOffsets/TileOffsets or ByteCounts tags (no RAW payload declarations)"
        ], metrics

    if not isinstance(offsets, list):
        offsets = [offsets]
    if not isinstance(byte_counts, list):
        byte_counts = [byte_counts]

    if len(offsets) != len(byte_counts) or len(offsets) == 0:
        return "IMAGE_CORRUPTED", [
            f"Malformed DNG payload layout: offsets count ({len(offsets)}) != byte_counts count ({len(byte_counts)})"
        ], metrics

    total_payload_bytes = sum(byte_counts)
    metrics["payload_bytes"] = total_payload_bytes

    # Check minimum required payload bytes for uncompressed RAW
    bits_per_sample = read_tag_full(raw_ifd_tags, 258)
    compression = read_tag_full(raw_ifd_tags, 259)
    if isinstance(bits_per_sample, list) and len(bits_per_sample) > 0:
        bits_per_sample = bits_per_sample[0]
    if not bits_per_sample:
        bits_per_sample = 16

    if isinstance(compression, list) and len(compression) > 0:
        compression = compression[0]

    # Tag 259: Compression is mandatory in TIFF/DNG
    if compression is None:
        return "IMAGE_CORRUPTED", ["Incomplete DNG: missing required Compression tag (259)"], metrics

    metrics["compression"] = compression

    if compression == 1:
        # Standard uncompressed RAW (Android DngCreator baseline)
        min_payload = int(dng_w * dng_h * (bits_per_sample / 8.0))
        if total_payload_bytes < min_payload:
            reasons.append(
                f"DNG payload too small for uncompressed RAW: expected at least {min_payload} bytes, got {total_payload_bytes}"
            )
            return "IMAGE_CORRUPTED", reasons, metrics
    else:
        # Compressed DNG (e.g. 7=Lossless JPEG, 8=Deflate): container/offsets validated, but pixel payload requires specialized codec
        reasons.append(
            f"DNG compression scheme {compression} requires dedicated codec; pixel payload quality inconclusive"
        )

    # Validate every strip / tile offset and boundary
    dead_sections = 0
    sampled_u16_blocks = []
    sample_block_size = 256 * 1024  # 256 KB per sample point
    raw_u16_dtype = np.dtype(f"{endian}u2")

    with open(path, "rb") as f:
        for idx, (off, cnt) in enumerate(zip(offsets, byte_counts)):
            if off <= 0 or cnt <= 0:
                reasons.append(f"Invalid DNG chunk #{idx}: offset={off}, count={cnt}")
                return "IMAGE_CORRUPTED", reasons, metrics
            if off + cnt > file_size:
                reasons.append(
                    f"DNG payload chunk #{idx} truncated: offset {off} + {cnt} bytes exceeds file size {file_size}"
                )
                return "IMAGE_CORRUPTED", reasons, metrics

            # Multi-point sampling across the chunk (head, middle, tail)
            if compression == 1:
                sample_offsets = [off]
                if cnt > sample_block_size * 2:
                    sample_offsets.append(off + (cnt // 2))
                    sample_offsets.append(off + cnt - sample_block_size)

                for s_off in sample_offsets:
                    f.seek(s_off)
                    buf = f.read(min(sample_block_size, off + cnt - s_off))
                    u16 = np.frombuffer(buf, dtype=raw_u16_dtype)
                    if len(u16) > 0:
                        if int(np.max(u16)) == 0:
                            dead_sections += 1
                        sampled_u16_blocks.append(u16)

    # Inspect sampled RAW pixel payload across chunks
    if sampled_u16_blocks:
        all_samples = np.concatenate(sampled_u16_blocks)
        p_min = int(np.min(all_samples))
        p_max = int(np.max(all_samples))
        p_mean = float(np.mean(all_samples))
        p_std = float(np.std(all_samples))

        metrics["raw_min"] = p_min
        metrics["raw_max"] = p_max
        metrics["mean_y"] = round(p_mean, 2)
        metrics["std_y"] = round(p_std, 2)

        if p_max == 0:
            reasons.append("Dead DNG buffer: all RAW payload bytes are zero (p_max=0)")
        elif dead_sections > 0:
            reasons.append(f"Dead DNG buffer section: {dead_sections} sampled payload sections are completely zero")
        elif p_std < 2.0:
            reasons.append(f"Solid/Dead DNG frame: pixel variance near zero (std={p_std:.2f})")

    status = "PASS"
    if any("corrupt" in r.lower() or "invalid" in r.lower() or "missing" in r.lower() or "non-raw" in r.lower() or "mismatch" in r.lower() for r in reasons):
        status = "IMAGE_CORRUPTED"
    elif reasons:
        status = "QUALITY_SUSPECT"

    return status, reasons, metrics


def is_heic_file(path, fmt=None):
    """
    Identifies whether a file is an ISOBMFF HEIC/HEIF image by format hint, extension,
    or magic brand bytes (ftypheic, ftypmif1, ftypmsf1, etc.).
    """
    fmt_lower = (fmt or "").lower()
    if fmt_lower in ("heic", "heif"):
        return True
    if path.lower().endswith((".heic", ".heif")):
        return True
    try:
        with open(path, "rb") as f:
            head = f.read(32)
        if len(head) >= 12 and head[4:8] == b"ftyp":
            brand = head[8:12]
            if brand in (b"heic", b"heix", b"hevc", b"hevx", b"mif1", b"msf1", b"heim", b"heis"):
                return True
    except Exception:
        pass
    return False


def decode_image_bgr(path, fmt=None):
    """
    Safely decodes an encoded image (JPEG, JPEGR, HEIC) to a BGR NumPy matrix.
    Uses pillow_heif for HEIC/HEIF and falls back between cv2 and PIL as needed.
    Returns (img_bgr, error_msg).
    """
    is_heic = is_heic_file(path, fmt)

    if is_heic and HAS_PIL:
        try:
            import pillow_heif
            pillow_heif.register_heif_opener()
            with Image.open(path) as pimg:
                pimg_rgb = pimg.convert("RGB")
                return cv2.cvtColor(np.array(pimg_rgb), cv2.COLOR_RGB2BGR), None
        except Exception as e:
            return None, f"HEIC decode failed: {e}"

    if HAS_CV2:
        img_bgr = cv2.imread(path)
        if img_bgr is not None:
            return img_bgr, None

    if HAS_PIL:
        try:
            try:
                import pillow_heif
                pillow_heif.register_heif_opener()
            except Exception:
                pass
            with Image.open(path) as pimg:
                pimg_rgb = pimg.convert("RGB")
                return cv2.cvtColor(np.array(pimg_rgb), cv2.COLOR_RGB2BGR), None
        except Exception as e:
            return None, f"Image decode failed: OpenCV and PIL both failed ({e})"

    return None, "Image decode failed: unable to decode into BGR matrix"


def inspect_image(path, expected_w, expected_h, expected_sha256=None, fmt=None):
    """
    Performs comprehensive image quality and integrity inspection for JPEG, JPEG_R, HEIC, RAW, and DNG.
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

    fmt_lower = (fmt or "").lower()
    is_dng = path.lower().endswith(".dng") or fmt_lower == "dng"
    is_raw = path.lower().endswith(".raw") or fmt_lower == "raw"
    is_heic = is_heic_file(path, fmt)

    # ==================== DNG Container Inspection Lane ====================
    if is_dng:
        dng_status, dng_reasons, dng_metrics = inspect_dng_file(path, expected_w, expected_h, expected_sha256)
        metrics.update(dng_metrics)
        reasons.extend(dng_reasons)
        if dng_status == "IMAGE_CORRUPTED" or any("corrupt" in r.lower() or "invalid" in r.lower() or "missing" in r.lower() or "mismatch" in r.lower() for r in reasons):
            return "IMAGE_CORRUPTED", reasons, metrics
        elif reasons or dng_status == "QUALITY_SUSPECT":
            return "QUALITY_SUSPECT", reasons, metrics
        return dng_status, reasons, metrics

    # ==================== RAW16 Sensor Buffer Inspection Lane ====================
    if is_raw:
        raw_status, raw_reasons, raw_metrics = inspect_raw_buffer(path, expected_w, expected_h)
        metrics.update(raw_metrics)
        reasons.extend(raw_reasons)
        if raw_status == "IMAGE_CORRUPTED" or any("corrupt" in r.lower() or "truncated" in r.lower() or "mismatch" in r.lower() for r in reasons):
            return "IMAGE_CORRUPTED", reasons, metrics
        elif reasons or raw_status == "QUALITY_SUSPECT":
            return "QUALITY_SUSPECT", reasons, metrics
        return raw_status, reasons, metrics

    # ==================== Standard Encoded Image Lane (JPEG, JPEGR, HEIC) ====================
    # PIL verification (catches truncated headers and stream errors)
    if HAS_PIL:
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
        img_bgr, decode_err = decode_image_bgr(path, fmt=fmt)
        if img_bgr is None:
            return "IMAGE_CORRUPTED", [decode_err or "Image decode returned None"], metrics

        h, w, _ = img_bgr.shape
        metrics["width"] = w
        metrics["height"] = h

        # Check resolution matches expectation (allow rotation/transpose)
        expected_set = {expected_w, expected_h}
        actual_set = {w, h}
        if expected_set != {0} and actual_set != expected_set:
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

        # 6. Border color artifact check (e.g. green edge strip caused by stride mismatch/cropping failure)
        h_border = max(2, min(16, int(h * 0.01)))
        w_border = max(2, min(16, int(w * 0.01)))
        edge_slices = [
            ("right", img_bgr[:, -w_border:], img_bgr[:, -w_border*4:-w_border]),
            ("left", img_bgr[:, :w_border], img_bgr[:, w_border:w_border*4]),
            ("bottom", img_bgr[-h_border:, :], img_bgr[-h_border*4:-h_border, :]),
            ("top", img_bgr[:h_border, :], img_bgr[h_border:h_border*4, :]),
        ]
        for edge_name, edge, inner in edge_slices:
            if edge.size == 0 or inner.size == 0:
                continue
            e_b, e_g, e_r = [float(np.mean(edge[:, :, ch])) for ch in range(3)]
            i_b, i_g, i_r = [float(np.mean(inner[:, :, ch])) for ch in range(3)]
            e_rb = (e_r + e_b) / 2.0 + 1e-4
            i_rb = (i_r + i_b) / 2.0 + 1e-4
            e_g_ratio = e_g / e_rb
            i_g_ratio = i_g / i_rb
            if e_g > 80.0 and e_g_ratio > 1.40 and (e_g_ratio - i_g_ratio > 0.30):
                reasons.append(f"Border color artifact: {edge_name} edge shows green strip (G/RB={e_g_ratio:.2f} vs inner={i_g_ratio:.2f})")
            elif e_r > 1.4 * e_g and e_b > 1.4 * e_g and (i_r < 1.2 * i_g or i_b < 1.2 * i_g):
                reasons.append(f"Border color artifact: {edge_name} edge shows pink/magenta strip")

        # 7. Localized Tile/Block anomaly check (e.g. 8x8 grid corrupted blocks)
        gh, gw = 8, 8
        tile_h, tile_w = h // gh, w // gw
        if tile_h >= 16 and tile_w >= 16:
            green_blocks = 0
            dead_blocks = 0
            for r_idx in range(gh):
                for c_idx in range(gw):
                    tile = img_bgr[r_idx*tile_h:(r_idx+1)*tile_h, c_idx*tile_w:(c_idx+1)*tile_w]
                    t_b, t_g, t_r = [float(np.mean(tile[:, :, ch])) for ch in range(3)]
                    t_rb = (t_r + t_b) / 2.0 + 1e-4
                    if t_g > 100.0 and (t_g / t_rb) > 1.9:
                        green_blocks += 1
                    t_gray = cv2.cvtColor(tile, cv2.COLOR_BGR2GRAY)
                    if float(np.std(t_gray)) < 0.5 and (float(np.mean(t_gray)) < 1.0 or float(np.mean(t_gray)) > 254.0):
                        dead_blocks += 1
            if green_blocks >= 2:
                reasons.append(f"Localized color anomaly: {green_blocks} tiles heavily green dominant")
            if dead_blocks >= 4:
                reasons.append(f"Localized dead blocks: {dead_blocks} tiles solid black/white")

    status = "PASS"
    if any("corrupt" in r.lower() or "decode" in r.lower() or "truncated" in r.lower() or "mismatch" in r.lower() for r in reasons):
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
    status, reasons, metrics = inspect_image(local_image_path, width, height, expected_sha256, fmt=fmt)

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
