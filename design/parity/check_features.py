#!/usr/bin/env python3
"""检查功能目录、场景、去向词和四份生成文件。--base 提示评审时要核对的差异。"""

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from generate_features import ROOT, generate, read

PLATFORMS = {"web", "phone", "tv", "car", "windows"}
SCENES = {
    ("settings", "homeAdmin"): None, ("player", "withMv"): None,
    ("song", "onlineReady"): "library", ("song", "localEligible"): "local",
    ("queue", "localEligible"): "local", ("server", "homeAdmin"): "server",
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def validate(data):
    require(isinstance(data, dict) and set(data) == {"schema", "terms", "features"}
            and type(data["schema"]) is int and data["schema"] == 1, "需要 schema 1、terms 和 features")
    terms = data["terms"]
    require(isinstance(terms, dict) and set(terms) == {"library", "local", "server"}
            and all(isinstance(v, str) and re.fullmatch(r"[一-鿿]+", v) for v in terms.values())
            and len(set(terms.values())) == len(terms), "去向词缺失、重复或无效")
    require(isinstance(data["features"], list) and data["features"], "features 应为非空列表")
    ids = set()
    for entry in data["features"]:
        require(isinstance(entry, dict) and not entry.keys() - {
            "id", "surface", "when", "term", "required", "omit", "gap"}, f"未知字段 {entry}")
        key = entry.get("id")
        require(isinstance(key, str) and re.fullmatch(r"[a-z][\w-]*(?:\.[a-z][\w-]*)?", key, re.ASCII)
                and key not in ids, f"无效或重复 id {key}")
        ids.add(key)
        surface, when = entry.get("surface"), entry.get("when")
        require(isinstance(surface, str) and isinstance(when, str) and (surface, when) in SCENES
                and surface == (key.split(".")[0] if "." in key else "settings"), f"{key} 未识别场景 {surface}/{when}")
        term = SCENES[surface, when]
        require(entry.get("term") == term and ("term" in entry) == bool(term), f"{key} 去向词应为 {term}")
        required = entry.get("required")
        require(isinstance(required, list) and all(isinstance(p, str) for p in required), f"{key} 缺少 required 列表")
        platforms = required.copy()
        for name in ("omit", "gap"):
            reasons = entry.get(name, {})
            require(isinstance(reasons, dict) and all(isinstance(v, str) and v.strip() for v in reasons.values()),
                    f"{key} {name} 每端都要说明理由")
            platforms.extend(reasons)
        require(sorted(platforms) == sorted(PLATFORMS), f"{key} 应恰好覆盖五端，实际为 {platforms}")


def review(base, data):
    def before(path):
        return subprocess.check_output(["git", "show", f"{base}:{path}"], cwd=ROOT, text=True)

    exists = subprocess.check_output(["git", "ls-tree", "--name-only", base, "--", "design/features.json"], cwd=ROOT)
    entries = json.loads(before("design/features.json"))["features"] if exists else []
    old = {f["id"]: f for f in entries}
    current = {f["id"]: f for f in data["features"]}
    for key in sorted(old.keys() - current.keys()):
        print(f"删除入口 {key}，评审时请说明理由")
    for key, entry in current.items():
        previous = old.get(key, {})
        for p in sorted(set(previous.get("required", [])) - set(entry["required"])):
            print(f"{key} {p} 不再要求：{entry.get('omit', {}).get(p) or entry['gap'][p]}")
        for p, reason in entry.get("gap", {}).items():
            if p not in previous.get("gap", {}):
                print(f"{key} {p} 新增 gap：{reason}")
    # 只提示新增的设置键。是否真的可见和可用由各端的权限与操作测试判断。
    for path, pattern in [
        ("web/src/settings.ts", r"item\('([\w-]+)'"),
        ("android-native/app/src/main/java/com/trackferry/nativeapp/ui/SettingsDirectory.kt", r'entry\("([\w-]+)"'),
        ("windows-native/src/TrackFerry.Desktop/Services/SettingsCatalog.cs", r'new\("([\w-]+)"'),
        ("android-tv/app/src/main/java/com/trackferry/tv/TvMineScreen.kt", r"add\(SettingItem\.(\w+)"),
    ]:
        added = set(re.findall(pattern, (ROOT / path).read_text(encoding="utf-8"))) - set(re.findall(pattern, before(path)))
        if added - current.keys():
            print(f"{path} 请确认新增设置的适用端：{sorted(added - current.keys())}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="评审时对比的提交")
    args = parser.parse_args()
    try:
        data = read()
        validate(data)
        generate(data["terms"], check=True)
        if args.base:
            review(args.base, data)
        for f in data["features"]:
            for platform, reason in f.get("gap", {}).items():
                print(f"gap {platform} {f['id']}：{reason}")
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        sys.exit(f"design/features.json：{exc}")
