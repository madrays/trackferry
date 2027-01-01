"""Generate local decoder samples. Requires ffmpeg, Monkey's Audio 'mac' and Musepack 'mpcenc'."""
import struct
import subprocess
import sys
from pathlib import Path


def dsd():
    rate = 2822400
    size = 4096 * 344
    channel = ((b'\x5b' * 400 + b'\x54' * 400) * (size // 800 + 1))[:size]
    head = struct.pack('<4s3Q4sQ6IQ2I4sQ', b'DSD ', 28, 92 + 2 * size, 0, b'fmt ', 52,
                       1, 0, 2, 2, rate, 1, size * 8, 4096, 0, b'data', 12 + 2 * size)
    yield 'dsf', head + b''.join(channel[i:i + 4096] * 2 for i in range(0, size, 4096))

    def chunk(name, data):
        return name + struct.pack('>Q', len(data)) + data
    prop = b'SND ' + chunk(b'FS  ', struct.pack('>I', rate)) + chunk(b'CHNL', b'\0\2SLFTSRGT')
    prop += chunk(b'CMPR', b'DSD \3DSD')
    body = b'DSD ' + chunk(b'FVER', b'\1\5\0\0') + chunk(b'PROP', prop)
    yield 'dff', chunk(b'FRM8', body + chunk(b'DSD ', bytes(x for x in channel for _ in range(2))))


def tak():
    # Mono click train. Each 4096-sample block starts with one pulse and zero residuals.
    def crc(data):
        c = 0xb704ce
        for x in data:
            c ^= x << 16
            for _ in range(8):
                c = ((c << 1) ^ (0x864cfb if c & 0x800000 else 0)) & 0xffffff
        return data + c.to_bytes(3, 'little')

    count = 44
    info = (2 | 4 << 10 | (count * 4096) << 14 | (44100 - 6000) << 52 | 8 << 70).to_bytes(10, 'little')
    out = b'tBaK\1\r\0\0' + crc(info) + bytes(4)
    for i in range(count):
        last = int(i == count - 1)
        frame = (0xa0ff | (2 + last) << 16 | i << 19).to_bytes(5, 'little')
        if last:
            frame += (4095).to_bytes(2, 'little')
        out += crc(frame + info + b'\0') + crc(((5000 + i) << 1).to_bytes(4, 'little'))
    return out


def generate(folder):
    folder.mkdir(exist_ok=True, parents=True)
    for ext, contents in [*dsd(), ('tak', tak())]:
        (folder / ('tone.' + ext)).write_bytes(contents)

    def run(*args):
        subprocess.run(args, cwd=folder, check=True)
    ff = ['ffmpeg', '-loglevel', 'error', '-y']
    run(*ff, '-f', 'lavfi', '-i', 'aevalsrc=0.3*sin(2*PI*(311*t+21*t*t)):s=44100:d=4', '-ac', '2', 'tone.wav')
    for ext, codec in [('wv', 'wavpack'), ('aiff', 'pcm_s24be'), ('opus', 'libopus'), ('tta', 'tta'),
                       ('dts', 'dca'), ('wma', 'wmav2')]:
        run(*ff, '-i', 'tone.wav', '-strict', '-2', '-c:a', codec, 'tone.' + ext)
    run('mpcenc', '--silent', '--overwrite', 'tone.wav', 'tone.mpc')
    run('mac', 'tone.wav', 'tone.ape', '-c2000')
    run(*ff, '-f', 'lavfi', '-i', 'anoisesrc=seed=123:r=44100:d=45', '-ac', '2', 'long.wav')
    run('mac', 'long.wav', 'long.ape', '-c2000')
    for i, (start, end) in enumerate([(0, 12137), (12137, 21804)]):
        run(*ff, '-i', 'tone.wav', '-af', f'atrim=start_sample={start}:end_sample={end}', f'{i}.wav')
        run('mac', f'{i}.wav', f'{i}.ape', '-c2000')
        run(*ff, '-i', f'{i}.wav', '-c:a', 'wavpack', f'{i}.wv')


if __name__ == '__main__':
    generate(Path(sys.argv[1]))
