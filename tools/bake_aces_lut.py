"""Bake the official ACES 2.0 SDR output transform using OpenColorIO 2.5.1 and NumPy."""

from pathlib import Path
import gzip

import numpy as np
import PyOpenColorIO as ocio

SIZE = 65
SHAPER_SCALE = 64.0
HDR_MAX = 1024.0
SHAPER_RANGE = np.log2(1 + SHAPER_SCALE * HDR_MAX)


def decode(coordinates):
    return np.expm1(coordinates * SHAPER_RANGE * np.log(2)) / SHAPER_SCALE


def transform(processor, rgb):
    samples = np.ascontiguousarray(rgb, dtype=np.float32)
    processor.applyRGB(samples)
    return np.clip(samples, 0, 1)


def trilinear(volume, coordinates):
    position = coordinates * (SIZE - 1)
    lo = np.minimum(position.astype(int), SIZE - 2)
    fraction = position - lo
    rgb = np.zeros_like(coordinates)
    for dz in (0, 1):
        for dy in (0, 1):
            for dx in (0, 1):
                corner = np.array([dx, dy, dz])
                weight = np.prod(np.where(corner, fraction, 1 - fraction), axis=1)
                x, y, z = (lo + corner).T
                rgb += volume[z, y, x, :3] * weight[:, None]
    return rgb


def main():
    config = ocio.Config.CreateFromBuiltinConfig("ocio://cg-config-v4.0.0_aces-v2.0_ocio-v2.5")
    display = ocio.DisplayViewTransform(
        src="Linear Rec.709 (sRGB)",
        display="sRGB - Display",
        view="ACES 2.0 - SDR 100 nits (Rec.709)",
    )
    processor = config.getProcessor(display).getDefaultCPUProcessor()
    axis = decode(np.linspace(0, 1, SIZE))
    # Vulkan texel order: red varies fastest, then green, then blue.
    b, g, r = np.meshgrid(axis, axis, axis, indexing="ij")
    rgb = transform(processor, np.stack((r, g, b), axis=-1).reshape(-1, 3))
    volume = np.ones((SIZE, SIZE, SIZE, 4), dtype="<f2")
    volume[..., :3] = rgb.reshape(SIZE, SIZE, SIZE, 3)

    rng = np.random.default_rng(42)
    neutral = np.repeat(np.linspace(0, 1, 1024)[:, None], 3, axis=1)
    coordinates = np.vstack((rng.random((100_000, 3)), neutral))
    expected = transform(processor, decode(coordinates))
    error = np.max(np.abs(trilinear(volume, coordinates) - expected), axis=1)
    print(f"sRGB error: p99={np.quantile(error, 0.99):.5f}, max={error.max():.5f}")
    output = Path(__file__).resolve().parents[1] / "src/main/resources/assets/pathtracer/luts/aces2-srgb.rgba16f.gz"
    output.write_bytes(gzip.compress(volume.tobytes(), mtime=0))


def bake_hdr():
    config = ocio.Config.CreateFromBuiltinConfig("ocio://cg-config-v4.0.0_aces-v2.0_ocio-v2.5")
    display = ocio.DisplayViewTransform(
        src="Linear Rec.709 (sRGB)",
        display="Rec.2100-PQ - Display",
        view="ACES 2.0 - HDR 1000 nits (Rec.2020)",
    )
    processor = config.getProcessor(display).getDefaultCPUProcessor()
    axis = decode(np.linspace(0, 1, SIZE))
    b, g, r = np.meshgrid(axis, axis, axis, indexing="ij")
    pq = transform(processor, np.stack((r, g, b), axis=-1).reshape(-1, 3)).astype(np.float64)
    # ST 2084 EOTF. scRGB uses linear Rec.709 coordinates with 1.0 at 80 cd/m².
    m1, m2 = 2610 / 16384, 2523 / 32
    c1, c2, c3 = 3424 / 4096, 2413 / 128, 2392 / 128
    p = pq ** (1 / m2)
    linear = 125 * (np.maximum(p - c1, 0) / (c2 - c3 * p)) ** (1 / m1)
    rec2020_to_rec709 = np.array([
        [1.660491, -0.587641, -0.072850],
        [-0.124550, 1.132900, -0.008350],
        [-0.018151, -0.100579, 1.118730],
    ])
    scrgb = linear @ rec2020_to_rec709.T
    assert np.isfinite(scrgb).all() and scrgb.max() > 1
    volume = np.ones((SIZE, SIZE, SIZE, 4), dtype="<f2")
    volume[..., :3] = scrgb.reshape(SIZE, SIZE, SIZE, 3)
    output = Path(__file__).resolve().parents[1] / "src/main/resources/assets/pathtracer/luts/aces2-scrgb.rgba16f.gz"
    output.write_bytes(gzip.compress(volume.tobytes(), mtime=0))
    print(f"HDR scRGB range: {scrgb.min():.3f} .. {scrgb.max():.3f}")


if __name__ == "__main__":
    main()
    bake_hdr()
