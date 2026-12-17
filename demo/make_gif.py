#!/usr/bin/env python3
"""Runs demo.sh for real and turns what it printed into docs/img/demo.gif.

The text is the demo's actual output. Only the timing is changed: waiting is cut and each line stays up long
enough to read. Needs Docker, ffmpeg, Pillow and a Mac (for the Menlo font).
"""
import os
import re
import subprocess
import tempfile

from PIL import Image, ImageDraw, ImageFont

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "docs", "img", "demo.gif")
SIZE, LINE, PAD, BAR = 22, 32, 28, 44
WIDTH, ROWS, FPS = 920, 15, 10
BG, TITLE_BG, FG, DIM = "#0d1117", "#161b22", "#e6edf3", "#8b949e"
COLOURS = {"31": "#ff7b72", "32": "#56d364", "2": DIM}
REGULAR = ImageFont.truetype("/System/Library/Fonts/Menlo.ttc", SIZE, index=0)
BOLD = ImageFont.truetype("/System/Library/Fonts/Menlo.ttc", SIZE, index=1)
SMALL = ImageFont.truetype("/System/Library/Fonts/Menlo.ttc", 16, index=0)


def draw_line(draw, y, line):
    x, font, colour = PAD, REGULAR, FG
    for part in re.split(r"(\x1b\[\d+m)", line):
        code = re.fullmatch(r"\x1b\[(\d+)m", part)
        if not code:
            draw.text((x, y), part, font=font, fill=colour)
            x += draw.textlength(part, font=font)
        elif code[1] == "0":
            font, colour = REGULAR, FG
        elif code[1] == "1":
            font = BOLD
        else:
            colour = COLOURS[code[1]]
    assert x <= WIDTH - PAD, "line too wide: " + line


def frame(lines):
    image = Image.new("RGB", (WIDTH, BAR + PAD * 2 + ROWS * LINE), BG)
    draw = ImageDraw.Draw(image)
    draw.rectangle((0, 0, WIDTH, BAR), fill=TITLE_BG)
    draw.text((PAD, 13), "Crash-Safe Payments Ledger: live run, waiting cut", font=SMALL, fill=DIM)
    for i, line in enumerate(lines[-ROWS:]):
        draw_line(draw, BAR + PAD + i * LINE, line)
    return image


def seconds(line):
    """How long to leave the screen still after this line appears."""
    if "Every cent" in line:
        return 4.0
    if "KILL" in line:
        return 1.6
    if "receipt" in line:
        return 0.5
    if re.match(r"\x1b\[1m\d", line):
        return 1.2
    return 1.8 if line.strip() else 0


run = subprocess.run([os.path.join(HERE, "demo.sh")], env=dict(os.environ, AUTO="1"), stdout=subprocess.PIPE,
                     universal_newlines=True, check=True)
lines = run.stdout.rstrip("\n").split("\n")[2:]  # skip the "Starting the bank" line and the blank after it
with tempfile.TemporaryDirectory() as tmp:
    n = 0
    for i, line in enumerate(lines):
        picture = frame(lines[:i + 1])
        for _ in range(round(seconds(line) * FPS)):
            picture.save(os.path.join(tmp, "%04d.png" % n))
            n += 1
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-framerate", str(FPS), "-i", os.path.join(tmp, "%04d.png"),
                    "-filter_complex", "split[a][b];[a]palettegen=max_colors=48[p];[b][p]paletteuse=dither=none",
                    "-loop", "0", OUT], check=True)
print("%s: %.0f seconds, %d KB" % (os.path.normpath(OUT), n / FPS, os.path.getsize(OUT) // 1024))
