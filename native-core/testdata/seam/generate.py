"""用本机 ffmpeg 生成两段接续正弦。保留编码后的短样本供离线测试。"""
import math
from pathlib import Path
import struct
import subprocess
import sys

rate = 48000
cut = 12137
for index, (start, end) in enumerate([(0, cut), (cut, cut + 9667)]):
    pcm = b"".join(struct.pack("<hh", *([round(16000 * math.sin(2 * math.pi * 111 * i / cut))] * 2))
                   for i in range(start, end))
    for ext, args in [("flac", ["-compression_level", "8"]),
                      ("mp3", ["-c:a", "libmp3lame", "-b:a", "192k"]),
                      ("m4a", ["-c:a", "aac", "-b:a", "192k", "-movie_timescale", str(rate)])]:
        tags = [] if index else ["-metadata", "REPLAYGAIN_TRACK_GAIN=+6.0 dB",
                                 "-metadata", "REPLAYGAIN_TRACK_PEAK=0.8",
                                 "-metadata", "REPLAYGAIN_ALBUM_GAIN=-3.5 dB"]
        subprocess.run([sys.argv[1] if len(sys.argv) > 1 else "ffmpeg", "-loglevel", "error", "-y",
                        "-f", "s16le", "-ar", str(rate), "-ac", "2", "-i", "-", *args, *tags,
                        Path(__file__).with_name(f"{index}.{ext}")], input=pcm, check=True)
