#!/usr/bin/env python3
"""Measure APK contents without rewriting or altering the signed APK."""

import argparse
from collections import defaultdict
from pathlib import Path
import zipfile


def category(name):
    parts = name.split("/")
    if parts[0] == "lib" and len(parts) >= 3:
        return f"Native libraries ({parts[1]})"
    if "/" not in name and name.startswith("classes") and name.endswith(".dex"):
        return "DEX bytecode"
    if name.startswith(("assets/dexopt/", "assets/updater_dm/")):
        return "ART / update profiles"
    if name.startswith("assets/"):
        return "Assets"
    if name.startswith("res/") or name == "resources.arsc":
        return "Android resources"
    return "Manifest / metadata"


def measure(apk):
    totals = defaultdict(lambda: [0, 0, 0])
    entries = []
    with zipfile.ZipFile(apk) as archive:
        for item in archive.infolist():
            if item.is_dir():
                continue
            group = totals[category(item.filename)]
            group[0] += item.compress_size
            group[1] += item.file_size
            group[2] += 1
            entries.append((item.compress_size, item.file_size, item.filename))
    return apk.stat().st_size, totals, sorted(entries, reverse=True)


def mib(n):
    return f"{n / (1024 * 1024):.2f}"


def report(apk, baseline=None, limit=25):
    size, groups, entries = measure(apk)
    lines = [
        "## APK size audit",
        "",
        f"APK: **{apk.name}** — **{mib(size)} MiB** ({size:,} bytes).",
        "",
    ]
    if baseline:
        old_size, old_groups, _ = measure(baseline)
        delta = size - old_size
        lines += [f"Baseline: {baseline.name} — {mib(old_size)} MiB. "
                  f"Change: {delta:+,} bytes ({delta / old_size:+.2%}).", ""]
    else:
        old_groups = {}
    lines += [
        "| Component | APK payload (MiB) | Uncompressed contents (MiB) | Entries |",
        "| --- | ---: | ---: | ---: |",
    ]
    for group, (compressed, uncompressed, count) in sorted(groups.items(), key=lambda pair: -pair[1][0]):
        lines.append(f"| {group} | {mib(compressed)} | {mib(uncompressed)} | {count} |")
    payload = sum(group[0] for group in groups.values())
    lines += [
        f"| ZIP/signing/alignment overhead | {mib(size - payload)} | — | — |",
        "",
        "Uncompressed ZIP sizes are not installed size: Android's native-library extraction, "
        "ART compilation, downloaded add-ons, user data and caches can add space.",
        "",
        f"### Largest {min(limit, len(entries))} individual APK entries",
        "",
        "| Path | APK payload (MiB) | Uncompressed (MiB) |",
        "| --- | ---: | ---: |",
    ]
    for compressed, uncompressed, name in entries[:limit]:
        escaped = name.replace("|", r"\|").replace("\n", "").replace("\r", "")
        lines.append(f"| `{escaped}` | {mib(compressed)} | {mib(uncompressed)} |")
    if baseline:
        lines += ["", "### Component size changes", "", "| Component | Change (bytes) |",
                  "| --- | ---: |"]
        for group in sorted(set(groups) | set(old_groups)):
            new = groups.get(group, (0, 0, 0))[0]
            old = old_groups.get(group, (0, 0, 0))[0]
            lines.append(f"| {group} | {new - old:+,} |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--top", type=int, default=25)
    args = parser.parse_args()
    if args.top < 0:
        parser.error("--top must be non-negative")
    print(report(args.apk, args.baseline, args.top), end="")


if __name__ == "__main__":
    main()
