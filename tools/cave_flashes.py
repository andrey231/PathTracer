import argparse
from pathlib import Path

import cv2
import numpy as np


def flash_metrics(folder):
    files = sorted(folder.glob("still*.png"))
    if len(files) < 2:
        raise ValueError("Expected at least two fixed-camera still*.png captures")
    tiles = []
    for path in files:
        frame = cv2.imread(str(path), cv2.IMREAD_GRAYSCALE)
        if frame is None or frame.shape != (1440, 2560):
            raise ValueError(f"Expected a 2560x1440 capture at {path}")
        tiles.append(cv2.resize(frame.astype(np.float32), (160, 90), interpolation=cv2.INTER_AREA))
    frames = np.stack(tiles)
    baseline = np.median(frames, axis=0)
    y, x = np.indices(baseline.shape)
    region = (x > 3) & (x < 156) & (y > 3) & (y < 57) & ((abs(x - 80) > 3) | (abs(y - 45) > 3))
    mask = region & (baseline > 3) & (baseline < 65)
    if not mask.any():
        raise ValueError("No shadow tiles in the selected region")
    delta = np.where(mask, frames - baseline, 0)
    peak = delta.max(axis=0)
    frame, row, col = np.unravel_index(delta.argmax(), delta.shape)
    print(folder, len(files), "frames", mask.sum(), "tiles", (peak > 6).sum(), "above 6",
          "p99/max", np.percentile(peak[mask], [99, 100]).round(2),
          files[frame].name, "xy", col * 16, row * 16)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Measure local brightness spikes in a frozen 1440p cave scene")
    parser.add_argument("folders", type=Path, nargs="+")
    for folder in parser.parse_args().folders:
        flash_metrics(folder)
