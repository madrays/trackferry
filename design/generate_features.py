#!/usr/bin/env python3
"""生成各端测试用的去向词。--check 只比对，不写文件。"""

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "design/features.json"
HEAD = "// 由 design/generate_features.py 从 design/features.json 生成，不要手改。\n"


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"重复键 {key}")
        result[key] = value
    return result


def read():
    return json.loads(SOURCE.read_text(encoding="utf-8"), object_pairs_hook=unique)


def outputs(terms):
    words = {k: json.dumps(v, ensure_ascii=False) for k, v in terms.items()}
    ts = "".join(f"  {k}: {v},\n" for k, v in words.items())
    yield "web/tests/featureTerms.ts", HEAD + "export const featureTerms = {\n" + ts + "} as const;\n"
    for app, package in [("native", "nativeapp"), ("tv", "tv")]:
        kt = "".join(f"    const val {k.upper()} = {v}\n" for k, v in words.items())
        path = f"android-{app}/app/src/test/java/com/trackferry/{package}/FeatureTerms.kt"
        yield path, HEAD + f"package com.trackferry.{package}\n\nobject FeatureTerms {{\n" + kt + "}\n"
    cs = "".join(f"    public const string {k.capitalize()} = {v};\n" for k, v in words.items())
    yield "windows-native/tests/TrackFerry.Desktop.Tests/FeatureTerms.cs", (
        HEAD + "namespace TrackFerry.Desktop.Tests;\n\ninternal static class FeatureTerms\n{\n" + cs + "}\n")


def generate(terms, check):
    stale = []
    for rel, want in outputs(terms):
        path = ROOT / rel
        if check:
            if not path.is_file() or path.read_text(encoding="utf-8") != want:
                stale.append(rel)
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(want, encoding="utf-8")
    if stale:
        raise ValueError("请运行 python3 design/generate_features.py 重新生成\n" + "\n".join(stale))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    try:
        generate(read()["terms"], parser.parse_args().check)
    except (ValueError, KeyError, OSError) as e:
        sys.exit(str(e))
