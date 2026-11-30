"""Regenerate the synthetic Main10 PQ fixture with FFmpeg + libx265 (no external assets)."""
from array import array
from pathlib import Path
import subprocess
import sys

output = Path(__file__).resolve().parents[2] / "app/app/src/androidTest/assets/hevc-main10-pq.mp4"
output.parent.mkdir(parents=True, exist_ok=True)
width, height, frames = 160, 96, 12


def pq(nits):
    # SMPTE ST 2084, absolute linear light in cd/m².
    v = (nits / 10000) ** (2610 / 16384)
    return ((3424 / 4096 + 2413 / 128 * v) / (1 + 2392 / 128 * v)) ** (2523 / 32)


def yuv(rgb):
    r, g, b = map(pq, rgb)
    y = .2627 * r + .6780 * g + .0593 * b
    return (round(64 + 876 * y), round(512 + 448 * (b-y) / .9407),
            round(512 + 448 * (r-y) / .7373))


bars = list(map(yuv, [(0, 0, 0), (1, 1, 1), (20, 20, 20), (100, 100, 100), (1000, 1000, 1000),
                      (200, 0, 0), (0, 200, 0), (0, 0, 200), (200, 200, 0), (200, 0, 200)]))
samples = array("H")
for frame in range(frames):
    for component in range(3):
        scale = 1 if component == 0 else 2
        for y in range(0, height, scale):
            for x in range(0, width, scale):
                bar = x // 16 + (frame if y >= height // 2 else 0)
                samples.append(bars[bar % len(bars)][component])
if sys.byteorder != "little":
    samples.byteswap()
subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "rawvideo",
                "-pix_fmt", "yuv420p10le", "-s", f"{width}x{height}", "-framerate", "12",
                "-i", "pipe:0", "-c:v", "libx265", "-preset", "ultrafast", "-tag:v", "hvc1",
                "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc",
                "-color_range", "tv", "-x265-params",
                "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:pools=1:frame-threads=1:bframes=2:hdr10=1:repeat-headers=1:log-level=error:"
                "master-display=G(8500,39850)B(6550,2300)R(35400,14600)WP(15635,16450)L(10000000,1):max-cll=1000,400",
                "-crf", "16", "-movflags", "+faststart", str(output)], input=samples.tobytes(), check=True)

# This small P010 strip is decoded from the encoded HEVC fixture, not an idealized pixel array.
strip = output.parents[2] / "test/resources/hdr-pq-first-strip.p010"
strip.parent.mkdir(parents=True, exist_ok=True)
subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", str(output),
                "-frames:v", "1", "-vf", "crop=160:2:0:0", "-pix_fmt", "p010le",
                "-f", "rawvideo", str(strip)], check=True)
