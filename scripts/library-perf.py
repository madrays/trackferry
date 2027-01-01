"""虚构大曲库，详见 docs/library-perf.md。仅使用临时目录和回环服务。"""
import argparse
import ctypes as c
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys
import tempfile
import time


def replay(pages, library):
    """与手机和 Windows 共用同一套 SQLite 命令，逐页回放服务端响应。"""
    import resource

    lib = c.CDLL(library)
    ptr, string = c.c_void_p, c.c_char_p
    lib.tf_library_open.argtypes, lib.tf_library_open.restype = [string], ptr
    lib.tf_library_call.argtypes, lib.tf_library_call.restype = [ptr, string], ptr
    lib.tf_core_free_string.argtypes = lib.tf_library_close.argtypes = [ptr]
    lib.tf_core_free_string.restype = lib.tf_library_close.restype = None
    target = Path(pages).with_suffix(".sqlite")
    if target.exists():
        raise FileExistsError(target)
    db = os.fsencode(target)
    result = {}

    def call(body):
        raw = lib.tf_library_call(handle, body)
        if not raw:
            raise RuntimeError("曲库调用失败")
        try:
            response = json.loads(c.string_at(raw))
        finally:
            lib.tf_core_free_string(raw)
        if not response["ok"]:
            raise RuntimeError(response)
        return response["data"]

    def measure(key, action):
        start = time.perf_counter()
        data = action()
        result["core." + key] = (time.perf_counter() - start) * 1000
        return data

    def query(key, **cmd):
        return measure(key, lambda: call(json.dumps(dict(op=key.split(".")[0], **cmd)).encode()))

    def sync():
        call(b'{"op":"begin"}')
        with open(pages, "rb") as stream:
            for page in stream:
                call(b'{"op":"apply","page":' + page + b'}')
        stats = call(b'{"op":"commit"}')
        if stats["track_count"] != int(os.environ["TF_PERF_SIZE"]):
            raise ValueError(stats)

    handle = lib.tf_library_open(db)
    try:
        measure("sync", sync)
    finally:
        lib.tf_library_close(handle)
    handle = measure("open", lambda: lib.tf_library_open(db))
    try:
        query("stats")
        page = query("page.first", kind="tracks", limit=50)
        query("page.next", kind="tracks", after=page["next"], limit=50)
        query("page.artists", kind="artists", limit=24)
        query("artist_tracks", name="林舟0000")
        query("shelf")
        query("tracks_by_ids", ids=list(map(str, range(1, 501))))
        for word in ["海", "海岸000010", "不存在的歌"]:
            query("search." + word, query=word, limit=200)
        query("folder_tree")
        query("folder_detail")
        result["core.hostPeak.MiB"] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / (
            1048576 if sys.platform == "darwin" else 1024)
    finally:
        lib.tf_library_close(handle)
    if os.environ.get("TF_PERF_CLIENTS"):
        result.update(clients(Path(pages).resolve().parent, library))
    print("PERF", json.dumps(result))


def clients(directory, library):
    root = Path(__file__).resolve().parent.parent
    env = dict(os.environ, TF_PERF_FIXTURE=str(directory))
    env.setdefault("DOTNET_ROLL_FORWARD", "Major")
    if sys.platform == "darwin":
        env.setdefault("JAVA_HOME", "/opt/homebrew/opt/openjdk@17")
        env.setdefault("ANDROID_HOME", str(Path.home() / "Library/Android/sdk"))
    gradle = ["./gradlew", "-q", "-I", "../scripts/library-perf/hosts.gradle",
              ":app:testDebugUnitTest", "--tests", "*.LibraryPerfTest"]
    commands = [
        ("phone", "android-native", [*gradle, "-PtrackferryNativeTestLibrary=" + library]),
        ("tv", "android-tv", gradle),
        ("windows", "scripts/library-perf/windows",
         ["dotnet", "run", "-c", "Release", "-p:NuGetAudit=false", "--", library]),
    ]
    result = {}
    for label, folder, cmd in commands:
        subprocess.run(cmd, cwd=root / folder, env=env, check=True, stdout=sys.stderr)
        result.update(json.loads((directory / (label + ".json")).read_text()))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sizes", nargs="+", type=int, default=[35000, 100000, 170000])
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--web", action="store_true", help="用已构建网页和 Chromium")
    parser.add_argument("--core", type=Path, help="原生核心动态库")
    parser.add_argument("--clients", action="store_true", help="加测手机、电视和 Windows 宿主代码，需 --core")
    args = parser.parse_args()
    if args.runs < 1 or min(args.sizes) < 1000:
        parser.error("至少 1 轮、每档至少 1000 首")
    if args.clients and not args.core:
        parser.error("--clients 需要 --core")
    root = Path(__file__).resolve().parent.parent
    env = dict(os.environ, TF_PERF_CLIENTS="1" if args.clients else "",
               TF_PERF_WEB="1" if args.web else "",
               TF_PERF_CORE=str(args.core.resolve()) if args.core else "")
    with tempfile.TemporaryDirectory() as tmp:
        binary = str(Path(tmp) / "library.test")
        subprocess.run(["go", "test", "-tags", "perf", "-c", "-o", binary, "./internal/api"],
                       cwd=root, check=True)
        for n in args.sizes:
            env["TF_PERF_SIZE"] = str(n)
            samples = []
            for i in range(args.runs):
                print(f"{n} ({i+1}/{args.runs})", file=sys.stderr, flush=True)
                process = subprocess.run([binary, "-test.run=^TestLibraryPerf$", "-test.v"],
                                         cwd=root / "internal/api", env=env, stdout=subprocess.PIPE,
                                         text=True)
                if process.returncode:
                    sys.stderr.write(process.stdout)
                    process.check_returncode()
                sample = {}
                for line in process.stdout.splitlines():
                    if line.startswith("PERF "):
                        sample.update(json.loads(line[5:]))
                if "load" not in sample:
                    raise ValueError(process.stdout)
                samples.append(sample)
            print(json.dumps({"tracks": n, "runs": args.runs, "median": {
                key: round(statistics.median(s[key] for s in samples), 3) for key in samples[0]
            }}, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--replay"]:
        replay(*sys.argv[2:])
    else:
        main()
