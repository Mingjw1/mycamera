#!/usr/bin/env bash
# MyCamera All-Cameras & All-Resolutions Test Suite Launcher

echo "=========================================================="
echo "  MyCamera All-Cameras & All-Resolutions Test Suite"
echo "=========================================================="

python3 tools/test_all_cameras_capture.py "$@"
