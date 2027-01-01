"""Run after the Android toolchain and FFmpeg source are cached. No publishing."""
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

root = Path(__file__).resolve().parents[2]
with tempfile.TemporaryDirectory() as scratch:
    temp = Path(scratch)
    make = temp / 'make'
    # Keep the two builds in make long enough to expose concurrent writers, even on a warm cache.
    make.write_text("""#!/bin/sh
set -eu
guard=".check-writer-$TF_BUILD_PROBE"
mkdir "$guard" || { echo "concurrent make in $PWD" >&2; exit 23; }
trap 'rmdir "$guard"' EXIT
sleep 1
"$TF_REAL_MAKE" "$@"
""")
    make.chmod(0o755)
    env = dict(os.environ, PATH=str(temp) + os.pathsep + os.environ['PATH'],
               TF_REAL_MAKE=shutil.which('make'), TF_BUILD_PROBE=temp.name)
    outputs = [temp / app for app in ('phone', 'tv')]
    builds = [subprocess.Popen([root / 'scripts/build-decode.sh', 'android', out], env=env) for out in outputs]
    codes = [build.wait() for build in builds]
    assert codes == [0, 0], codes
    for abi in ('arm64-v8a', 'armeabi-v7a'):
        libs = [(out / abi / 'libtfdecode.so').read_bytes() for out in outputs]
        assert libs[0] and libs[0] == libs[1], abi
