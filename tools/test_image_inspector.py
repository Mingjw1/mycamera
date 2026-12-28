#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Unit tests for test_all_cameras_capture.py Image Inspector logic.
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import numpy as np
import cv2
from PIL import Image

from test_all_cameras_capture import inspect_image


class ImageInspectorTest(unittest.TestCase):

    def setUp(self):
        self.tmp_dir = tempfile.mkdtemp()

    def test_normal_image_passes(self):
        # Create synthetic realistic photo (random color texture)
        img = np.random.randint(40, 200, (600, 800, 3), dtype=np.uint8)
        path = os.path.join(self.tmp_dir, "normal.jpg")
        cv2.imwrite(path, img, [cv2.IMWRITE_JPEG_QUALITY, 90])

        status, reasons, metrics = inspect_image(path, 800, 600)
        self.assertEqual(status, "PASS")
        self.assertEqual(reasons, [])
        self.assertGreater(metrics["entropy"], 3.0)
        self.assertGreater(metrics["std_y"], 10.0)

    def test_zero_byte_file_fails(self):
        path = os.path.join(self.tmp_dir, "empty.jpg")
        with open(path, "wb") as f:
            pass

        status, reasons, _ = inspect_image(path, 800, 600)
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("small" in r.lower() or "empty" in r.lower() for r in reasons))

    def test_truncated_jpeg_fails(self):
        path = os.path.join(self.tmp_dir, "truncated.jpg")
        with open(path, "wb") as f:
            f.write(b"\xFF\xD8\xFF\xE0\x00\x10JFIF\x00\x01\x01\x01\x00`\x00`\x00\x00\xFF\xDB\x00C\x00bad_data")

        status, reasons, _ = inspect_image(path, 800, 600)
        self.assertEqual(status, "IMAGE_CORRUPTED")

    def test_solid_black_frame_flagged(self):
        img = np.zeros((480, 640, 3), dtype=np.uint8)
        path = os.path.join(self.tmp_dir, "black.jpg")
        cv2.imwrite(path, img)

        status, reasons, metrics = inspect_image(path, 640, 480)
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("solid" in r.lower() or "variance" in r.lower() or "black" in r.lower() for r in reasons))

    def test_green_screen_anomaly_flagged(self):
        # YUV 0 produces RGB ~ (0, 135, 0)
        img = np.zeros((480, 640, 3), dtype=np.uint8)
        img[:, :, 1] = 135  # G channel
        img[:, :, 0] = 0    # B channel
        img[:, :, 2] = 0    # R channel
        path = os.path.join(self.tmp_dir, "green.jpg")
        cv2.imwrite(path, img)

        status, reasons, metrics = inspect_image(path, 640, 480)
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("green" in r.lower() for r in reasons))

    def test_pink_magenta_anomaly_flagged(self):
        # Magenta: R=200, B=200, G=10
        img = np.zeros((480, 640, 3), dtype=np.uint8)
        img[:, :, 2] = 200  # R
        img[:, :, 0] = 200  # B
        img[:, :, 1] = 10   # G
        path = os.path.join(self.tmp_dir, "magenta.jpg")
        cv2.imwrite(path, img)

        status, reasons, metrics = inspect_image(path, 640, 480)
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("magenta" in r.lower() or "pink" in r.lower() for r in reasons))

    def test_border_green_artifact_detected(self):
        # Normal image with green strip on the right edge (stride alignment issue)
        img = np.random.randint(100, 160, (600, 800, 3), dtype=np.uint8)
        # Force rightmost 8 columns to bright green
        img[:, -8:, 0] = 70   # B
        img[:, -8:, 1] = 170  # G
        img[:, -8:, 2] = 70   # R
        path = os.path.join(self.tmp_dir, "border_green.jpg")
        cv2.imwrite(path, img, [cv2.IMWRITE_JPEG_QUALITY, 90])

        status, reasons, metrics = inspect_image(path, 800, 600)
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("border" in r.lower() or "green strip" in r.lower() for r in reasons))

    def test_raw_normal_passes(self):
        w, h = 640, 480
        # Simulated 10-bit raw sensor buffer (uint16 in range 64..1023)
        raw_pixels = np.random.randint(64, 512, (h, w), dtype=np.uint16)
        path = os.path.join(self.tmp_dir, "normal.raw")
        raw_pixels.tofile(path)

        status, reasons, metrics = inspect_image(path, w, h, fmt="raw")
        self.assertEqual(status, "PASS")
        self.assertEqual(reasons, [])
        self.assertGreater(metrics["raw_max"], 100)
        self.assertGreater(metrics["std_y"], 5.0)

    def test_raw_all_zeros_dead_buffer_flagged(self):
        w, h = 640, 480
        raw_pixels = np.zeros((h, w), dtype=np.uint16)
        path = os.path.join(self.tmp_dir, "dead.raw")
        raw_pixels.tofile(path)

        status, reasons, metrics = inspect_image(path, w, h, fmt="raw")
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("zero" in r.lower() or "dead" in r.lower() for r in reasons))

    def test_raw_truncated_fails(self):
        w, h = 640, 480
        # Truncate to half the size
        raw_pixels = np.random.randint(64, 512, (h // 2, w), dtype=np.uint16)
        path = os.path.join(self.tmp_dir, "truncated.raw")
        raw_pixels.tofile(path)

        status, reasons, metrics = inspect_image(path, w, h, fmt="raw")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("too small" in r.lower() or "truncated" in r.lower() for r in reasons))

    def test_raw_stride_padded_passes(self):
        # Test reviewer probe: w=640, h=480, stride=1344 (padding = 1344 - 640*2 = 64 bytes per row)
        w, h, stride = 640, 480, 1344
        full_bytes = bytearray(stride * h)
        for r in range(h):
            row_pixels = np.random.randint(64, 500, w, dtype=np.uint16).tobytes()
            full_bytes[r * stride : r * stride + w * 2] = row_pixels
        path = os.path.join(self.tmp_dir, f"RAW16_{w}x{h}_stride{stride}_RGGB_test.raw")
        with open(path, "wb") as f:
            f.write(full_bytes)

        status, reasons, metrics = inspect_image(path, w, h, fmt="raw")
        self.assertEqual(status, "PASS")
        self.assertEqual(reasons, [])
        self.assertEqual(metrics["row_stride"], stride)
        self.assertEqual(metrics["cfa"], "RGGB")
        self.assertGreater(metrics["std_y"], 10.0)

    def test_raw_stride_padded_truncated_fails(self):
        # Reviewer counter-example: stride=1344, truncated to naive w*h*2 = 614400 bytes
        w, h, stride = 640, 480, 1344
        full_bytes = bytearray(stride * h)
        for r in range(h):
            row_pixels = np.random.randint(64, 500, w, dtype=np.uint16).tobytes()
            full_bytes[r * stride : r * stride + w * 2] = row_pixels
        path = os.path.join(self.tmp_dir, f"RAW16_{w}x{h}_stride{stride}_RGGB_trunc.raw")
        with open(path, "wb") as f:
            f.write(full_bytes[:w * h * 2])

        status, reasons, metrics = inspect_image(path, w, h, fmt="raw")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("truncated" in r.lower() for r in reasons))

    def test_raw_cfa_mapping_bggr(self):
        w, h = 64, 64
        # Create patterned Bayer BGGR: B=300, R=100, Gr/Gb=200
        bayer = np.zeros((h, w), dtype=np.uint16)
        bayer[0::2, 0::2] = 300  # B in BGGR
        bayer[1::2, 1::2] = 100  # R in BGGR
        bayer[0::2, 1::2] = 200  # Gb
        bayer[1::2, 0::2] = 200  # Gr
        path = os.path.join(self.tmp_dir, f"RAW16_{w}x{h}_stride{w*2}_BGGR_test.raw")
        bayer.tofile(path)

        status, reasons, metrics = inspect_image(path, w, h, fmt="raw")
        self.assertEqual(status, "PASS")
        self.assertEqual(metrics["cfa"], "BGGR")
        self.assertAlmostEqual(metrics["mean_b"], 300.0, delta=1.0)
        self.assertAlmostEqual(metrics["mean_r"], 100.0, delta=1.0)
        self.assertAlmostEqual(metrics["mean_g"], 200.0, delta=1.0)

    def test_real_sample_green_edge_detected(self):
        sample_path = os.path.join(
            os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
            "test_output", "run_20261223_180821", "captures",
            "cam1_jpegr_3280x2460_cam1_jpegr_3280x2460_1798021445935.jpg"
        )
        if not os.path.exists(sample_path):
            self.skipTest(f"Historical fixture cam1_jpegr_3280x2460 not found at {sample_path}")
        status, reasons, metrics = inspect_image(sample_path, 3280, 2460)
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("green strip" in r.lower() or "border" in r.lower() for r in reasons))

    def test_synthetic_gradient_green_edge_detected(self):
        # Self-contained, deterministic test for stride-induced border green strip
        # Generates a smooth natural gradient background with an 8px green strip on right border
        h, w = 600, 800
        # Create subtle horizontal gradient: R,G,B around 110..140
        x_grad = np.linspace(110, 140, w, dtype=np.uint8)
        img = np.zeros((h, w, 3), dtype=np.uint8)
        img[:, :, 0] = x_grad  # B
        img[:, :, 1] = x_grad  # G
        img[:, :, 2] = x_grad  # R
        # Inject realistic stride padding uninitialized UV anomaly on rightmost 8 columns
        img[:, -8:, 0] = 75   # B
        img[:, -8:, 1] = 165  # G
        img[:, -8:, 2] = 80   # R
        path = os.path.join(self.tmp_dir, "synthetic_green_edge.jpg")
        cv2.imwrite(path, img, [cv2.IMWRITE_JPEG_QUALITY, 92])

        status, reasons, metrics = inspect_image(path, w, h)
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("green strip" in r.lower() or "border" in r.lower() for r in reasons))

    def test_dng_invalid_random_bytes_rejected(self):
        # Reviewer counter-example: 614400 random bytes named not_a_dng_640x480.dng
        path = os.path.join(self.tmp_dir, "not_a_dng_640x480.dng")
        with open(path, "wb") as f:
            f.write(np.random.randint(0, 255, 614400, dtype=np.uint8).tobytes())

        status, reasons, metrics = inspect_image(path, 640, 480, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("magic" in r.lower() or "invalid" in r.lower() or "dng" in r.lower() for r in reasons))

    def test_dng_ordinary_tiff_without_dng_tag_rejected(self):
        # Ordinary TIFF without DNGVersion tag should be rejected as invalid DNG
        w, h = 640, 480
        im = Image.new("I;16", (w, h), color=200)
        path = os.path.join(self.tmp_dir, "ordinary_tiff.dng")
        im.save(path, format="TIFF")

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("dngversion" in r.lower() or "non-dng" in r.lower() for r in reasons))

    def test_dng_tiff_with_fake_dng_tag_rejected(self):
        # Reviewer counter-example: Ordinary TIFF with only DNGVersion tag (PhotometricInterpretation is 1, not CFA 32803)
        from PIL.TiffImagePlugin import ImageFileDirectory_v2
        w, h = 640, 480
        ifd = ImageFileDirectory_v2()
        ifd[50706] = (1, 4, 0, 0)
        arr = np.random.randint(64, 500, (h, w), dtype=np.uint16)
        im = Image.fromarray(arr)
        path = os.path.join(self.tmp_dir, "fake_cfa_dng.dng")
        im.save(path, format="TIFF", tiffinfo=ifd)

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("non-dng" in r.lower() or "dngbackwardversion" in r.lower() or "non-raw" in r.lower() or "photometric" in r.lower() for r in reasons))

    def test_dng_tiff_with_fake_cfa_photometric_only_rejected(self):
        # Reviewer counter-example: TIFF with DNGVersion and PhotometricInterpretation=32803, but missing
        # DNGBackwardVersion (50707), UniqueCameraModel (50708), and CFA pattern tags (33421, 33422)
        import struct
        w, h = 640, 480
        data_len = w * h * 2
        data_offset = 200
        buf = bytearray(data_offset + data_len)
        struct.pack_into('<2sHI', buf, 0, b'II', 42, 8)
        # Only inject 50706 and 262
        tags = [
            (256, 4, 1, w),
            (257, 4, 1, h),
            (262, 3, 1, 32803),  # CFA
            (273, 4, 1, data_offset),
            (279, 4, 1, data_len),
            (50706, 1, 4, 0x00000401),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into('<H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val in tags:
            struct.pack_into('<HHI', buf, pos, t_id, t_type, count)
            struct.pack_into('<I', buf, pos + 8, val)
            pos += 12
        struct.pack_into('<I', buf, pos, 0)
        path = os.path.join(self.tmp_dir, "fake_cfa_photometric.dng")
        with open(path, "wb") as f:
            f.write(bytes(buf))

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("missing" in r.lower() or "dngbackwardversion" in r.lower() or "uniquecameramodel" in r.lower() for r in reasons))

    def _build_authentic_cfa_dng(self, w, h, all_zeros=False, is_big_endian=False):
        import struct
        endian = ">" if is_big_endian else "<"
        magic = b"MM" if is_big_endian else b"II"
        model_str = b"MyCamera\x00"
        num_tags = 13
        ifd_size = 2 + num_tags * 12 + 4
        model_offset = 8 + ifd_size
        data_offset = model_offset + len(model_str) + 32
        data_len = w * h * 2
        if all_zeros:
            data_bytes = bytes(data_len)
        else:
            raw_u16 = np.random.randint(64, 500, w * h, dtype=np.uint16)
            data_bytes = raw_u16.astype(f"{endian}u2").tobytes()
        buf = bytearray(data_offset + data_len)
        struct.pack_into(f'{endian}2sHI', buf, 0, magic, 42, 8)
        cfa_dim_bytes = struct.pack(f'{endian}HH', 2, 2)
        cfa_pat_bytes = bytes([0, 1, 1, 2])
        dng_ver_bytes = bytes([1, 4, 0, 0])
        dng_back_bytes = bytes([1, 1, 0, 0])
        tags = [
            (256, 4, 1, struct.pack(f'{endian}I', w)),
            (257, 4, 1, struct.pack(f'{endian}I', h)),
            (258, 3, 1, struct.pack(f'{endian}H', 16) + b'\x00\x00'),
            (259, 3, 1, struct.pack(f'{endian}H', 1) + b'\x00\x00'),
            (262, 3, 1, struct.pack(f'{endian}H', 32803) + b'\x00\x00'),  # CFA
            (273, 4, 1, struct.pack(f'{endian}I', data_offset)),
            (278, 4, 1, struct.pack(f'{endian}I', h)),
            (279, 4, 1, struct.pack(f'{endian}I', data_len)),
            (33421, 3, 2, cfa_dim_bytes),
            (33422, 1, 4, cfa_pat_bytes),
            (50706, 1, 4, dng_ver_bytes),
            (50707, 1, 4, dng_back_bytes),
            (50708, 2, len(model_str), struct.pack(f'{endian}I', model_offset)),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into(f'{endian}H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val_b in tags:
            struct.pack_into(f'{endian}HHI', buf, pos, t_id, t_type, count)
            buf[pos + 8 : pos + 12] = val_b
            pos += 12
        struct.pack_into(f'{endian}I', buf, pos, 0)
        buf[model_offset : model_offset + len(model_str)] = model_str
        buf[data_offset : data_offset + data_len] = data_bytes
        return bytes(buf)

    def test_dng_valid_with_cfa_raw_passes(self):
        # Valid authentic DNG with PhotometricInterpretation=CFA (32803) and healthy RAW payload
        w, h = 640, 480
        dng_bytes = self._build_authentic_cfa_dng(w, h, all_zeros=False)
        path = os.path.join(self.tmp_dir, "valid_cfa.dng")
        with open(path, "wb") as f:
            f.write(dng_bytes)

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "PASS")
        self.assertEqual(metrics["width"], w)
        self.assertEqual(metrics["height"], h)
        self.assertEqual(metrics["photometric_interpretation"], 32803)
        self.assertGreater(metrics["std_y"], 10.0)

    def test_dng_big_endian_cfa_raw_passes(self):
        # Valid authentic Big-Endian (MM) DNG with CFA payload
        w, h = 640, 480
        dng_bytes = self._build_authentic_cfa_dng(w, h, all_zeros=False, is_big_endian=True)
        path = os.path.join(self.tmp_dir, "valid_be_cfa.dng")
        with open(path, "wb") as f:
            f.write(dng_bytes)

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "PASS")
        self.assertEqual(metrics["width"], w)
        self.assertEqual(metrics["height"], h)
        self.assertEqual(metrics["photometric_interpretation"], 32803)
        self.assertGreater(metrics["std_y"], 10.0)

    def test_dng_all_zeros_dead_buffer_flagged(self):
        # Valid DNG tags with PhotometricInterpretation=CFA (32803) but all-zero dead pixel payload
        w, h = 640, 480
        dng_bytes = self._build_authentic_cfa_dng(w, h, all_zeros=True)
        path = os.path.join(self.tmp_dir, "dead_cfa.dng")
        with open(path, "wb") as f:
            f.write(dng_bytes)

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("zero" in r.lower() or "dead" in r.lower() for r in reasons))


    def test_dng_missing_payload_offsets_rejected(self):
        # Reviewer counter-example: Valid DNG tags (DNGVersion, CFA, CameraModel etc.) but missing
        # StripOffsets/StripByteCounts and TileOffsets/TileByteCounts entirely (header only, no payload)
        import struct
        w, h = 640, 480
        model_str = b"MyCamera\x00"
        num_tags = 10
        ifd_size = 2 + num_tags * 12 + 4
        model_offset = 8 + ifd_size
        # Pad buffer to 2048 bytes to ensure test enters inspect_dng_file logic
        total_len = max(2048, model_offset + len(model_str))
        buf = bytearray(total_len)
        struct.pack_into('<2sHI', buf, 0, b'II', 42, 8)
        tags = [
            (256, 4, 1, w),
            (257, 4, 1, h),
            (258, 3, 1, 16),
            (259, 3, 1, 1),
            (262, 3, 1, 32803),  # CFA
            (33421, 3, 2, 0x00020002),
            (33422, 1, 4, 0x02010100),
            (50706, 1, 4, 0x00000401),
            (50707, 1, 4, 0x00000101),
            (50708, 2, len(model_str), model_offset),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into('<H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val in tags:
            struct.pack_into('<HHI', buf, pos, t_id, t_type, count)
            struct.pack_into('<I', buf, pos + 8, val)
            pos += 12
        struct.pack_into('<I', buf, pos, 0)
        buf[model_offset : model_offset + len(model_str)] = model_str

        path = os.path.join(self.tmp_dir, "dng_no_payload.dng")
        with open(path, "wb") as f:
            f.write(bytes(buf))

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("stripoffsets" in r.lower() or "missing" in r.lower() or "payload" in r.lower() or "small" in r.lower() for r in reasons))

    def test_dng_multi_strip_truncated_fails(self):
        # Multi-strip DNG with 2 strips where the second strip extends beyond EOF
        import struct
        w, h = 640, 480
        half_len = w * (h // 2) * 2
        model_str = b"MyCamera\x00"
        num_tags = 13
        ifd_size = 2 + num_tags * 12 + 4
        model_offset = 8 + ifd_size
        offsets_array_offset = model_offset + len(model_str)
        counts_array_offset = offsets_array_offset + 8
        data_offset = counts_array_offset + 8
        # File only contains the first half of payload, second half is truncated
        total_file_len = data_offset + half_len
        buf = bytearray(total_file_len)
        struct.pack_into('<2sHI', buf, 0, b'II', 42, 8)
        tags = [
            (256, 4, 1, w),
            (257, 4, 1, h),
            (258, 3, 1, 16),
            (259, 3, 1, 1),
            (262, 3, 1, 32803),
            (273, 4, 2, offsets_array_offset),   # 2 StripOffsets
            (278, 4, 1, h // 2),
            (279, 4, 2, counts_array_offset),    # 2 StripByteCounts
            (33421, 3, 2, 0x00020002),
            (33422, 1, 4, 0x02010100),
            (50706, 1, 4, 0x00000401),
            (50707, 1, 4, 0x00000101),
            (50708, 2, len(model_str), model_offset),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into('<H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val in tags:
            struct.pack_into('<HHI', buf, pos, t_id, t_type, count)
            struct.pack_into('<I', buf, pos + 8, val)
            pos += 12
        struct.pack_into('<I', buf, pos, 0)
        buf[model_offset : model_offset + len(model_str)] = model_str
        # Strip 1: offset=data_offset, count=half_len
        # Strip 2: offset=data_offset + half_len, count=half_len (points beyond total_file_len)
        struct.pack_into('<II', buf, offsets_array_offset, data_offset, data_offset + half_len)
        struct.pack_into('<II', buf, counts_array_offset, half_len, half_len)

        path = os.path.join(self.tmp_dir, "dng_multistrip_truncated.dng")
        with open(path, "wb") as f:
            f.write(bytes(buf))

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("truncated" in r.lower() for r in reasons))

    def test_dng_missing_dimensions_rejected(self):
        # Reviewer counter-example: Valid DNGVersion, CFA, CameraModel and payload, but missing
        # ImageWidth (256) or ImageLength (257) tags entirely
        import struct
        w, h = 640, 480
        data_len = w * h * 2
        model_str = b"MyCamera\x00"
        num_tags = 11  # omitted 256 and 257
        ifd_size = 2 + num_tags * 12 + 4
        model_offset = 8 + ifd_size
        data_offset = model_offset + len(model_str) + 32
        buf = bytearray(data_offset + data_len)
        struct.pack_into('<2sHI', buf, 0, b'II', 42, 8)
        tags = [
            # 256 and 257 are omitted!
            (258, 3, 1, 16),
            (259, 3, 1, 1),
            (262, 3, 1, 32803),
            (273, 4, 1, data_offset),
            (278, 4, 1, h),
            (279, 4, 1, data_len),
            (33421, 3, 2, 0x00020002),
            (33422, 1, 4, 0x02010100),
            (50706, 1, 4, 0x00000401),
            (50707, 1, 4, 0x00000101),
            (50708, 2, len(model_str), model_offset),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into('<H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val in tags:
            struct.pack_into('<HHI', buf, pos, t_id, t_type, count)
            struct.pack_into('<I', buf, pos + 8, val)
            pos += 12
        struct.pack_into('<I', buf, pos, 0)
        buf[model_offset : model_offset + len(model_str)] = model_str
        buf[data_offset : data_offset + data_len] = np.random.randint(64, 500, w * h, dtype=np.uint16).tobytes()

        path = os.path.join(self.tmp_dir, "dng_missing_dims.dng")
        with open(path, "wb") as f:
            f.write(bytes(buf))

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("imagewidth" in r.lower() or "missing" in r.lower() or "dimension" in r.lower() for r in reasons))

    def test_dng_tail_zero_dead_section_flagged(self):
        # Reviewer counter-example: Payload head (e.g. 256KB) has random valid data, but tail has zeros
        import struct
        w, h = 1024, 1024  # 1M pixels -> 2MB payload
        data_len = w * h * 2
        model_str = b"MyCamera\x00"
        num_tags = 13
        ifd_size = 2 + num_tags * 12 + 4
        model_offset = 8 + ifd_size
        data_offset = model_offset + len(model_str) + 32
        buf = bytearray(data_offset + data_len)
        struct.pack_into('<2sHI', buf, 0, b'II', 42, 8)
        tags = [
            (256, 4, 1, w),
            (257, 4, 1, h),
            (258, 3, 1, 16),
            (259, 3, 1, 1),
            (262, 3, 1, 32803),
            (273, 4, 1, data_offset),
            (278, 4, 1, h),
            (279, 4, 1, data_len),
            (33421, 3, 2, 0x00020002),
            (33422, 1, 4, 0x02010100),
            (50706, 1, 4, 0x00000401),
            (50707, 1, 4, 0x00000101),
            (50708, 2, len(model_str), model_offset),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into('<H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val in tags:
            struct.pack_into('<HHI', buf, pos, t_id, t_type, count)
            struct.pack_into('<I', buf, pos + 8, val)
            pos += 12
        struct.pack_into('<I', buf, pos, 0)
        buf[model_offset : model_offset + len(model_str)] = model_str
        # Head 256KB has random data; rest (1.75MB) is completely zero!
        head_data = np.random.randint(64, 500, 128 * 1024, dtype=np.uint16).tobytes()
        buf[data_offset : data_offset + len(head_data)] = head_data

        path = os.path.join(self.tmp_dir, "dng_tail_zero.dng")
        with open(path, "wb") as f:
            f.write(bytes(buf))

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("dead dng buffer section" in r.lower() or "zero" in r.lower() for r in reasons))

    def test_dng_missing_compression_tag_rejected(self):
        # Reviewer counter-example: Valid DNG but missing Compression tag (259)
        import struct
        w, h = 640, 480
        data_len = w * h * 2
        model_str = b"MyCamera\x00"
        num_tags = 12  # omitted 259
        ifd_size = 2 + num_tags * 12 + 4
        model_offset = 8 + ifd_size
        data_offset = model_offset + len(model_str) + 32
        buf = bytearray(data_offset + data_len)
        struct.pack_into('<2sHI', buf, 0, b'II', 42, 8)
        tags = [
            (256, 4, 1, w),
            (257, 4, 1, h),
            (258, 3, 1, 16),
            # 259 (Compression) is omitted!
            (262, 3, 1, 32803),
            (273, 4, 1, data_offset),
            (278, 4, 1, h),
            (279, 4, 1, data_len),
            (33421, 3, 2, 0x00020002),
            (33422, 1, 4, 0x02010100),
            (50706, 1, 4, 0x00000401),
            (50707, 1, 4, 0x00000101),
            (50708, 2, len(model_str), model_offset),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into('<H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val in tags:
            struct.pack_into('<HHI', buf, pos, t_id, t_type, count)
            struct.pack_into('<I', buf, pos + 8, val)
            pos += 12
        struct.pack_into('<I', buf, pos, 0)
        buf[model_offset : model_offset + len(model_str)] = model_str
        buf[data_offset : data_offset + data_len] = np.random.randint(64, 500, w * h, dtype=np.uint16).tobytes()

        path = os.path.join(self.tmp_dir, "dng_missing_compression.dng")
        with open(path, "wb") as f:
            f.write(bytes(buf))

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("compression" in r.lower() or "missing" in r.lower() for r in reasons))

    def test_dng_unsupported_compression_inconclusive(self):
        # Valid DNG with non-1 compression (e.g. 7 = Lossless JPEG) should be marked INCONCLUSIVE (QUALITY_SUSPECT)
        import struct
        w, h = 640, 480
        data_len = 10000  # compressed stream length
        model_str = b"MyCamera\x00"
        num_tags = 13
        ifd_size = 2 + num_tags * 12 + 4
        model_offset = 8 + ifd_size
        data_offset = model_offset + len(model_str) + 32
        buf = bytearray(data_offset + data_len)
        struct.pack_into('<2sHI', buf, 0, b'II', 42, 8)
        tags = [
            (256, 4, 1, w),
            (257, 4, 1, h),
            (258, 3, 1, 16),
            (259, 3, 1, 7),  # Compression = 7 (Lossless JPEG)
            (262, 3, 1, 32803),
            (273, 4, 1, data_offset),
            (278, 4, 1, h),
            (279, 4, 1, data_len),
            (33421, 3, 2, 0x00020002),
            (33422, 1, 4, 0x02010100),
            (50706, 1, 4, 0x00000401),
            (50707, 1, 4, 0x00000101),
            (50708, 2, len(model_str), model_offset),
        ]
        tags.sort(key=lambda t: t[0])
        pos = 8
        struct.pack_into('<H', buf, pos, len(tags))
        pos += 2
        for t_id, t_type, count, val in tags:
            struct.pack_into('<HHI', buf, pos, t_id, t_type, count)
            struct.pack_into('<I', buf, pos + 8, val)
            pos += 12
        struct.pack_into('<I', buf, pos, 0)
        buf[model_offset : model_offset + len(model_str)] = model_str
        buf[data_offset : data_offset + data_len] = b"\xFF\xD8\xFF\xC3" + bytes(data_len - 4)

        path = os.path.join(self.tmp_dir, "dng_compressed_7.dng")
        with open(path, "wb") as f:
            f.write(bytes(buf))

        status, reasons, metrics = inspect_image(path, w, h, fmt="dng")
        self.assertEqual(status, "QUALITY_SUSPECT")
        self.assertTrue(any("compression" in r.lower() or "codec" in r.lower() or "inconclusive" in r.lower() for r in reasons))

    def test_heic_decode_and_metrics_non_zero(self):
        # Verify decoding an actual HEIC file yields valid non-zero stats
        heic_sample = os.path.join(
            os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
            "test_output", "run_20261224_140725", "captures",
            "cam0_heic_4096x3072_cam0_heic_4096x3072_1798092950639.jpg"
        )
        if not os.path.exists(heic_sample):
            self.skipTest("Sample HEIC file not found")

        # Even with .jpg extension, smart sniffing identifies and decodes as HEIC
        status, reasons, metrics = inspect_image(heic_sample, 4096, 3072, fmt="heic")
        self.assertEqual(status, "PASS")
        self.assertEqual(reasons, [])
        self.assertGreater(metrics["mean_y"], 50.0)
        self.assertGreater(metrics["std_y"], 10.0)
        self.assertGreater(metrics["entropy"], 3.0)

    def test_corrupted_heic_flagged_as_corrupted(self):
        # File with ftypheic header but truncated/garbage payload must be flagged IMAGE_CORRUPTED
        corrupted_heic = b"\x00\x00\x00\x18ftypheic\x00\x00\x00\x00mif1heic" + b"\x00" * 2000
        path = os.path.join(self.tmp_dir, "corrupted.heic")
        with open(path, "wb") as f:
            f.write(corrupted_heic)

        status, reasons, metrics = inspect_image(path, 640, 480, fmt="heic")
        self.assertEqual(status, "IMAGE_CORRUPTED")
        self.assertTrue(any("failed" in r.lower() or "corrupt" in r.lower() for r in reasons))


if __name__ == "__main__":
    unittest.main()
