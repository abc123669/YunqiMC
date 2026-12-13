#!/usr/bin/env python3
"""Compare offline section packing, unpacking or edits in pinned Paper 132 and a compiled YunqiMC class."""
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
EDIT_FLAGS = ["-Xms128m", "-Xmx384m", "-XX:ActiveProcessorCount=2", "-XX:-UsePerfData", "-Xbatch", "-Djava.awt.headless=true"]
EDIT_CASES = [
    {"case": label, "registry": "29671", "edits": str(edits), "live_bits": str(bits), "iterations": str(calls)}
    for label, edits, bits, calls in (
        ("same", 1, 0, 100000), ("first", 1, 4, 40000), ("preset", 1, 5, 20000),
        ("partial", 64, 4, 20000), ("full", 4096, 4, 1000),
        ("mixed", 257, 15, 1000), ("mixed_after_pack", 257, 15, 1000),
    )
]


def checked(path, expected):
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f"Unexpected file hash: {path.name}")
    return path


def run(args, label, iteration, golden, classpath, digest, edits=False):
    flags = EDIT_FLAGS if edits else FLAGS
    probe = "SectionEditProbe" if edits else "PaletteProbe"
    result = subprocess.run(["java", *flags, "-cp", classpath, probe], cwd=args.out,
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
    metrics = (("bytes_per_section", "cpu_ns_per_section", "wall_ns_per_section") if edits else
               ("bytes_per_pack", "bytes_per_unpack", "ns_per_pack", "ns_per_unpack"))
    for row, expected in zip(rows, golden):
        if any(row[key] != value for key, value in expected.items()):
            raise ValueError(f"Fixture or output mismatch in {stem.name}: {expected}")
        if not edits and int(row["iterations"]) != 1600:
            raise ValueError(f"Unexpected iteration count in {stem.name}")
        for metric in metrics:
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
    parser.add_argument("--edits", action="store_true", help="Measure fresh sections and edits using the real block registry")
    args = parser.parse_args()
    if args.edits:
        golden = EDIT_CASES
        probe = "SectionEditProbe"
    else:
        with GOLDEN.open(encoding="utf8") as source:
            golden = list(csv.DictReader(source))
        if len(golden) != 9:
            raise ValueError("Invalid reference fixture count")
        probe = "PaletteProbe"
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
                    str(Path(__file__).with_name(probe + ".java").resolve())], check=True)
    paths = {"paper": (cp, baseline_sha), "candidate": (str(overlay) + os.pathsep + cp, candidate_sha)}
    samples = {label: [] for label in paths}
    for i in range(args.pairs):
        for label in (list(paths) if i % 2 == 0 else reversed(paths)):
            rows = run(args, label, i + 1, golden, *paths[label], edits=args.edits)
            samples[label].append(rows)
        print(f"Completed pair {i + 1}/{args.pairs}", flush=True)
    summary = {"class_sha256": {label: details[1] for label, details in paths.items()},
               "java": subprocess.run(["java", "-version"], text=True, capture_output=True, check=True).stderr.splitlines(),
               "probe": probe, "flags": EDIT_FLAGS if args.edits else FLAGS, "pairs": args.pairs, "cases": []}
    for index, expected in enumerate(golden):
        values = {name: [sample[index] for sample in runs] for name, runs in samples.items()}
        if args.edits:
            entry = {key: int(value) if key != "case" else value for key, value in expected.items()}
            title = entry["case"]
            metrics = ("cpu_ns_per_section", "bytes_per_section")
        else:
            entry = {"kind": expected["kind"], "distinct": int(expected["distinct"]),
                     "output_sha256": expected["output_sha256"], "nbt_sha256": expected["nbt_sha256"]}
            title = f"{entry['kind']}/{entry['distinct']}"
            metrics = ("bytes_per_pack", "bytes_per_unpack")
        for metric in metrics:
            observations = {name: median(float(row[metric]) for row in runs) for name, runs in values.items()}
            entry[f"median_{metric}"] = observations
            print(f"{title}: {observations['paper']:.2f} -> {observations['candidate']:.2f} {metric}")
        summary["cases"].append(entry)
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf8")


if __name__ == "__main__":
    main()
