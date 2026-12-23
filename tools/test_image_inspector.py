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


if __name__ == "__main__":
    unittest.main()
