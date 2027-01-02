"""Create the same synthetic tone as raw DTS and 14-bit little-endian DTS-CD."""
from pathlib import Path
import struct
import subprocess
import sys
import wave


def generate(folder):
    folder.mkdir(exist_ok=True, parents=True)
    raw = folder / 'core.dts'
    # 512 samples per frame, 1792 bytes before packing, 2048 bytes on CD.
    subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i',
                    'sine=frequency=311:sample_rate=44100:duration=4', '-ac', '2',
                    '-strict', '-2', '-c:a', 'dca', '-b:a', '1234800', '-y', raw], check=True)
    data = raw.read_bytes()
    words = bytearray()
    for i in range(0, len(data), 7):
        group = int.from_bytes(data[i:i+7], 'big')
        for shift in (42, 28, 14, 0):
            word = (group >> shift) & 0x3fff
            words.extend(struct.pack('<H', word | (0xc000 if word & 0x2000 else 0)))
    assert words[:4] == bytes.fromhex('ff1f00e8') and len(words) % 2048 == 0
    # CD slots allow zero padding. A sync word alone in ordinary PCM must stay PCM.
    padded = b''.join(data[i:i+1792] + bytes(256) for i in range(0, len(data), 1792)) + bytes(1024)
    pcm = bytes(1024) + data[:4] + bytes(16384)
    for name, samples in [('packed', words), ('padded', padded), ('pcm-sync', pcm)]:
        with wave.open(str(folder / (name + '.wav')), 'wb') as out:
            out.setparams((2, 2, 44100, 0, 'NONE', ''))
            out.writeframes(samples)


if __name__ == '__main__':
    generate(Path(sys.argv[1]))
