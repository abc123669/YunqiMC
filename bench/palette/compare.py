#!/usr/bin/env python3
"""Compare pack() and unpack() in pinned Paper 132 and a compiled YunqiMC class, using no worlds or servers."""
import argparse
import csv
import hashlib
import io
import json
import math
import os
from pathlib import Path
from statistics import median
import subprocess
from zipfile import ZipFile

PAPERCLIP = "5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba"
PAPER = "3a73f0cc4020a5eb45629a67629b14263331c68de45552f8505df8060fa8ed43"
TARGET = "net/minecraft/world/level/chunk/PalettedContainer.class"
FLAGS = ["-Xms128m", "-Xmx256m", "-XX:ActiveProcessorCount=2", "-Xbatch", "-XX:CompileThresholdScaling=0.25"]
GOLDEN = Path(__file__).with_name("golden.csv")


def checked(path, expected):
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f"Unexpected file hash: {path.name}")
    return path


def run(args, label, iteration, golden, classpath, digest):
    result = subprocess.run(["java", *FLAGS, "-cp", classpath, "PaletteProbe"], cwd=args.out,
                            text=True, capture_output=True, timeout=180)
    stem = args.out / f"{iteration:02d}-{label}"
    stem.with_suffix(".csv").write_text(result.stdout, encoding="utf8")
    stem.with_suffix(".log").write_text(result.stderr, encoding="utf8")
    result.check_returncode()
    if f"PalettedContainer.class sha256: {digest}" not in result.stderr.splitlines():
        raise ValueError(f"Wrong class loaded in {stem.name}")
    rows = list(csv.DictReader(io.StringIO(result.stdout)))
    if len(rows) != len(golden):
        raise ValueError(f"Incomplete samples in {stem.name}")
    for row, expected in zip(rows, golden):
        if any(row[key] != value for key, value in expected.items()):
            raise ValueError(f"Fixture or output mismatch in {stem.name}: {expected['kind']}/{expected['distinct']}")
        if int(row["iterations"]) != 1600:
            raise ValueError(f"Unexpected iteration count in {stem.name}")
        for metric in ("bytes_per_pack", "bytes_per_unpack", "ns_per_pack", "ns_per_unpack"):
            amount = float(row[metric])
            if not math.isfinite(amount) or amount <= 0:
                raise ValueError(f"Invalid measurement in {stem.name}: {metric}")
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--paper", type=Path, required=True, help="Isolated Paper 132 directory after paperclip.patchonly")
    parser.add_argument("--classes", type=Path, required=True, help="Compiled candidate classes directory")
    parser.add_argument("--out", type=Path, required=True, help="New directory for raw samples and summary")
    parser.add_argument("--pairs", type=int, default=5, choices=range(1, 21))
    args = parser.parse_args()
    with GOLDEN.open(encoding="utf8") as source:
        golden = list(csv.DictReader(source))
    if len(golden) != 9:
        raise ValueError("Invalid reference fixture count")
    paper = args.paper.resolve()
    candidate = args.classes.resolve()
    args.out = args.out.resolve()
    jar = checked(paper / "versions/1.21.11/paper-1.21.11.jar", PAPER)
    with ZipFile(checked(paper / "paper-1.21.11-132.jar", PAPERCLIP)) as clip:
        libraries = []
        for entry in clip.read("META-INF/libraries.list").decode().splitlines():
            sha, _, name = entry.split("\t")
            libraries.append(checked(paper / "libraries" / name, sha))
    with ZipFile(jar) as server:
        baseline_sha = hashlib.sha256(server.read(TARGET)).hexdigest()
    candidate_sha = hashlib.sha256((candidate / TARGET).read_bytes()).hexdigest()
    if baseline_sha == candidate_sha:
        raise ValueError("Refusing to compare Paper with an identical copy of itself")

    args.out.mkdir(parents=True, exist_ok=False)
    # Keep the other classes identical, even if --classes is a full Gradle build.
    overlay = args.out / "overlay"
    target = overlay / TARGET
    target.parent.mkdir(parents=True)
    target.write_bytes((candidate / TARGET).read_bytes())
    cp = os.pathsep.join(map(str, [args.out / "probe", jar, *libraries]))
    subprocess.run(["javac", "-proc:none", "-cp", cp, "-d", str(args.out / "probe"),
                    str(Path(__file__).with_name("PaletteProbe.java").resolve())], check=True)
    paths = {"paper": (cp, baseline_sha), "candidate": (str(overlay) + os.pathsep + cp, candidate_sha)}
    samples = {label: [] for label in paths}
    for i in range(args.pairs):
        for label in (list(paths) if i % 2 == 0 else reversed(paths)):
            rows = run(args, label, i + 1, golden, *paths[label])
            samples[label].append(rows)
        print(f"Completed pair {i + 1}/{args.pairs}", flush=True)
    summary = {"class_sha256": {label: details[1] for label, details in paths.items()},
               "java": subprocess.run(["java", "-version"], text=True, capture_output=True, check=True).stderr.splitlines(),
               "flags": FLAGS, "pairs": args.pairs, "cases": []}
    for index, expected in enumerate(golden):
        kind, count = expected["kind"], int(expected["distinct"])
        values = {name: [sample[index] for sample in runs] for name, runs in samples.items()}
        entry = {"kind": kind, "distinct": count, "output_sha256": expected["output_sha256"],
                 "nbt_sha256": expected["nbt_sha256"]}
        for op in ("pack", "unpack"):
            allocations = {name: median(float(row[f"bytes_per_{op}"]) for row in runs)
                           for name, runs in values.items()}
            entry[f"median_bytes_per_{op}"] = allocations
            print(f"{kind}/{count}: {allocations['paper']:.2f} -> {allocations['candidate']:.2f} B/{op}")
        summary["cases"].append(entry)
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf8")


if __name__ == "__main__":
    main()
