"""Exercise exactly the replaceable library shipped on the clients using local data only."""
import ctypes as c
import sys
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor

lib = c.CDLL(sys.argv[1])
root = Path(sys.argv[2])
reader = c.CFUNCTYPE(c.c_int, c.c_void_p, c.c_int64, c.c_void_p, c.c_int)
lib.tf_open.argtypes = (reader, c.c_void_p, c.c_int64, c.c_int, c.POINTER(c.c_int64))
lib.tf_open.restype = c.c_void_p
lib.tf_read.argtypes = (c.c_void_p, c.c_void_p, c.c_int)
lib.tf_seek.argtypes = (c.c_void_p, c.c_int64)
lib.tf_close.argtypes = (c.c_void_p,)


def check(path, short):
    data = path.read_bytes()
    received = 0
    cut = len(data)

    @reader
    def read(_, offset, dst, size):
        nonlocal received
        if offset >= cut and cut < len(data):
            return -1
        block = data[offset:min(cut, offset + size)]
        received += len(block)
        c.memmove(dst, block, len(block))
        return len(block)

    info = (c.c_int64 * 4)()
    buf = ((c.c_int16 if short else c.c_float) * 8192)()

    def read_all(decoder):
        samples = bytearray()
        while True:
            n = lib.tf_read(decoder, buf, 4096)
            assert n >= 0, (path, n)
            if not n:
                return samples
            samples += bytes(buf)[:n * stride]

    handle = lib.tf_open(read, None, len(data), short, info)
    assert handle, path
    rate, channels, frames, bits = info
    stride = channels * (2 if short else 4)
    if path.stem == 'long':
        assert lib.tf_seek(handle, 40 * rate) == 0
        assert lib.tf_read(handle, buf, 4096) == 4096
        print('APE 40s', received, '/', len(data))
        assert received < len(data) // 3
    else:
        samples = read_all(handle)
        actual = len(samples) // stride
        print(path.suffix, rate, channels, frames, actual, bits)
        assert 3.8 < actual / rate < 4.2 and any(samples), path
        for pos in [rate * 2 + 11, rate // 2, 0]:
            assert lib.tf_seek(handle, pos) == 0, (path, pos)
            assert lib.tf_read(handle, buf, 4096) == 4096
            assert bytes(buf)[:4096 * stride] == samples[pos * stride:(pos + 4096) * stride], (path, pos)
    lib.tf_close(handle)
    cut = len(data) // 3
    handle = lib.tf_open(read, None, len(data), short, info)
    if handle:
        while (n := lib.tf_read(handle, buf, 4096)) > 0:
            pass
        assert n == -2, (path, n)
        lib.tf_close(handle)
    else:
        assert info[0] == -2, path
    cut = len(data)
    data = data[:16] + bytes(len(data) - 16)
    assert not lib.tf_open(read, None, len(data), short, info) and info[0] == -1


# One current and one preloaded decoder must not share stream position, buffers or error state.
with ThreadPoolExecutor(max_workers=2) as workers:
    for ext in 'ape wv aiff opus dsf dff tta tak mpc wma dts'.split():
        jobs = [workers.submit(check, root / ('tone.' + ext), short) for short in (0, 1)]
        for job in jobs:
            job.result()
for short in (0, 1):
    check(root / 'long.ape', short)


def changed_source(first, replacement, short):
    data = (root / ('tone.' + first)).read_bytes()

    @reader
    def read(_, offset, dst, size):
        chunk = data[offset:offset + size]
        c.memmove(dst, chunk, len(chunk))
        return len(chunk)

    info = (c.c_int64 * 4)()
    handle = lib.tf_open(read, None, -1, short, info)
    assert handle
    # Reserve enough for either representation. Rejected replacements must never produce PCM.
    buf = (c.c_float * 128)()
    try:
        assert lib.tf_read(handle, buf, 32) == 32
        data = (root / ('tone.' + replacement)).read_bytes()
        assert lib.tf_seek(handle, 0) == -1
        assert lib.tf_read(handle, buf, 32) == -1, (first, replacement)
        assert lib.tf_seek(handle, 0) == -1
    finally:
        lib.tf_close(handle)


for short in (0, 1):
    changed_source('tak', 'aiff', short)
    changed_source('aiff', 'opus', short)
