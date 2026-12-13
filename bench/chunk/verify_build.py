#!/usr/bin/env python3
"""Verify two trusted, patch-only Paperclip builds and cross-read isolated generated chunks (JDK 21)."""
import argparse
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
from zipfile import ZipFile

SOURCE = Path(__file__).resolve().parent
PAPERCLIP = "5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba"
PAPER_SERVER = "3a73f0cc4020a5eb45629a67629b14263331c68de45552f8505df8060fa8ed43"
PAPER_REF = "c5eb0790f199da6c38d0a650e1e5cd5415b28185"
VANILLA_SERVER = "ec47239a8de246335e1d54f6ac319bd35641778eb4b6a6da06372840d02fcebc"
MOJANG = "f83b8e093865806f931c7e34aae41b177d4c076335263dd124c75d6d65dd1726"
# Captured independently from Minecraft 1.21.11 with this fixture; see docs/benchmark.md.
PACKETS = "1f4ccfecd46ce7d6c0fd15fb0dad02392ef0a3eb47cb545f376c29950aeee45f"
TARGET = "net/minecraft/world/level/chunk/PalettedContainer.class"
MAIN = "org.bukkit.craftbukkit.Main"
FLAGS = ["-Xms96m", "-Xmx512m", "-XX:ActiveProcessorCount=2", "-Djava.awt.headless=true"]


def require(condition, detail):
    if not condition:
        raise ValueError(detail)


def digest(path):
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
    return sha.hexdigest()


def manifest(jar):
    raw = jar.read("META-INF/MANIFEST.MF").replace(b"\r\n", b"\n").replace(b"\n ", b"").decode()
    attributes = {}
    for line in raw.split("\n\n", 1)[0].splitlines():
        key, value = line.split(": ", 1)
        require(key.lower() not in attributes, "Duplicate manifest key")
        attributes[key.lower()] = value
    return attributes


def entries(bundle, base, kind):
    root = base / kind
    files = {}
    for row in bundle.read(f"META-INF/{kind}.list").decode().splitlines():
        sha, key, name = row.split("\t")
        require(name.endswith(".jar") and not any(c in name for c in '\\:*;"')
                and not set(name.split("/")) & {"", ".", ".."}, f"Unexpected {kind} path")
        file = (root / name).resolve(strict=True)
        require(file.is_relative_to(root) and file.is_file(), f"Unexpected {kind} location")
        require(key not in files and file not in files.values(), f"Duplicate {kind} entry")
        require(digest(file) == sha, f"Unexpected SHA-256: {file.name}")
        files[key] = file
    require(files, f"No {kind} listed")
    return files


@dataclass(frozen=True)
class Build:
    name: str
    server: Path
    libraries: list[Path]
    api: Path
    version: str
    identity: str
    hashes: dict[str, str]


def verify_patch(bundle, server):
    files = [n for n in bundle.namelist() if not n.endswith("/")]
    require(len(files) == len(set(files)), "Duplicate archive member")
    patches = [row.split("\t") for row in bundle.read("META-INF/patches.list").decode().splitlines()
               if row.startswith("versions\t")]
    require(len(patches) == 1, "Expected one server patch")
    _, original, patch_hash, result, source, patch, output = patches[0]
    require(original == VANILLA_SERVER and source == "1.21.11/server-1.21.11.jar"
            and patch == source + ".patch", "Unexpected server patch input")
    member = "META-INF/versions/" + patch
    require([n for n in files if n.startswith("META-INF/versions/")] == [member],
            "Expected patch-only version payload")
    data = bundle.read(member)
    require(data.startswith(b"BSDIFF40") and hashlib.sha256(data).hexdigest() == patch_hash,
            "Unexpected server patch data")
    require(output == "1.21.11/" + server.name and digest(server) == result, "Patch output mismatch")


def inspect(clip, name, clip_sha, commit):
    clip = clip.resolve(strict=True)
    require(digest(clip) == clip_sha, f"Unexpected {name} Paperclip SHA-256")
    require(re.fullmatch(r"[0-9a-f]{40}", commit), "Pass the full 40-digit source commit")
    with ZipFile(clip) as bundle:
        require(manifest(bundle)["main-class"] == "io.papermc.paperclip.Main", "Unexpected launcher")
        require(bundle.read("META-INF/main-class").decode().strip() == MAIN, "Unexpected entry point")
        require(bundle.read("META-INF/download-context").decode().split("\t")[0] == MOJANG,
                "Unexpected Minecraft input")
        versions = entries(bundle, clip.parent, "versions")
        require(list(versions) == ["1.21.11"], "Unexpected Minecraft version list")
        server = versions["1.21.11"]
        verify_patch(bundle, server)
        libraries = entries(bundle, clip.parent, "libraries")
        group = "io.papermc.paper:paper-api" if name == "paper" else "dev.yunqimc:yunqimc-api"
        api = libraries.get(group + ":1.21.11-R0.1-SNAPSHOT")
        require(api is not None, "Expected API library missing")
    with ZipFile(server) as inner:
        attrs = manifest(inner)
        palette = hashlib.sha256(inner.read(TARGET)).hexdigest()
    server_sha = digest(server)
    if name == "paper":
        require(server_sha == PAPER_SERVER, "Unexpected reference server")
        brand, title, release = "papermc:paper", "Paper", "-"
    else:
        properties = (SOURCE.parents[1] / "gradle.properties").read_text(encoding="utf8")
        release = re.search(r"^yunqimcVersion=(\S+)$", properties, re.M).group(1)
        brand, title = "yunqimc:yunqimc", "YunqiMC"
    short = attrs["git-commit"]
    require(len(short) >= 7 and commit.startswith(short), "Server does not match the expected commit prefix")
    require(attrs["main-class"] == MAIN and attrs["brand-id"] == brand and attrs["brand-name"] == title
            and attrs["implementation-title"] == title, "Unexpected server identity")
    version = attrs["implementation-version"]
    require(version.startswith("1.21.11-") and version.endswith("-" + short), "Unexpected server version")
    identity = ",".join([brand, title, "1.21.11", short, release, palette])
    hashes = {"paperclip": clip_sha, "server": server_sha, "api": digest(api), "palette": palette}
    return Build(name, server, list(libraries.values()), api, version, identity, hashes)


def command(cwd, tool, classpath, *args):
    # Java argument files keep long library lists below the Windows process command line limit.
    paths = [path.as_posix() for path in classpath]
    require(all(not any(char in path for char in (os.pathsep, '*', '"', '\n', '\r', '\\')) for path in paths),
            "Unsupported classpath character")
    argfile = cwd / "classpath.args"
    argfile.write_text('-cp "' + os.pathsep.join(paths) + '"\n', encoding="utf8")
    result = subprocess.run([tool, "@classpath.args", *args], cwd=cwd, text=True, capture_output=True, timeout=180)
    if result.returncode:
        raise RuntimeError(f"{tool} failed in {cwd.name}:\n{result.stderr[-3000:]}\n{result.stdout[-1000:]}")
    return result.stdout.strip()


def verify_runtime(build, out, classes):
    cwd = out / f"{build.name}-identity"
    cwd.mkdir()
    paths = [build.server, *build.libraries]
    # -v is the print-version-only branch of the 1.21.11 CraftBukkit entry point.
    version = command(cwd, "java", paths, *FLAGS, MAIN, "-v")
    require(version == build.version, f"{build.name} version CLI mismatch")
    actual = command(cwd, "java", [classes, *paths], *FLAGS,
                     "RuntimeIdentity", str(build.server), str(build.api), build.name)
    require(actual == build.identity, f"{build.name} runtime metadata or class mismatch")
    require(not any((cwd / path).exists() for path in ("eula.txt", "server.properties", "world")),
            "Unexpected server files")
    return {"version": version, "identity": actual, "libraries": len(build.libraries), "sha256": build.hashes}


def exercise(build, out, classes, source=None):
    mode = "read" if source else "write"
    name = f"{build.name}-from-{source.name}" if source else build.name
    cwd = out / name
    cwd.mkdir()
    if source:
        shutil.copytree(out / source.name / "fixture", cwd / "fixture")
    command(cwd, "java", [classes, build.server, *build.libraries], *FLAGS, "ChunkArchiveProbe", mode)
    receipt = (cwd / "receipt.txt").read_text(encoding="ascii")
    require(receipt == f"{mode},4,96,533506,{PACKETS}\n", f"Unexpected receipt: {name}")
    return name


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--paper", type=Path, required=True, help="Pinned Paper 132 JAR with extracted siblings")
    parser.add_argument("--yunqi", type=Path, required=True, help="Trusted YunqiMC JAR with extracted siblings")
    parser.add_argument("--sha256", required=True, help="Expected YunqiMC Paperclip SHA-256")
    parser.add_argument("--commit", required=True, help="Full Git commit of the tested YunqiMC build")
    parser.add_argument("--out", type=Path, required=True, help="New directory for generated fixtures and receipts")
    args = parser.parse_args()
    paper = inspect(args.paper, "paper", PAPERCLIP, PAPER_REF)
    yunqi = inspect(args.yunqi, "yunqi", args.sha256, args.commit)
    require(paper.hashes["palette"] != yunqi.hashes["palette"], "Candidate contains the unchanged Paper class")
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    classes = out / "classes"
    command(out, "javac", [paper.server, *paper.libraries], "-proc:none", "-d", str(classes),
            str(SOURCE / "ChunkArchiveProbe.java"), str(SOURCE / "RuntimeIdentity.java"))
    builds = (paper, yunqi)
    verified = {build.name: verify_runtime(build, out, classes) for build in builds}
    writes = [exercise(build, out, classes) for build in builds]
    reads = [exercise(reader, out, classes, writer) for reader in builds for writer in builds]
    result = {"expected_source_commit": args.commit, "builds": verified, "writers": writes, "readers": reads,
              "fixture": {"chunks": 4, "sections": 96, "packet_bytes": 533506, "packet_sha256": PACKETS}}
    (out / "summary.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf8")
    print("Verified both runtimes, two writers and four reader combinations. No server was started.")


if __name__ == "__main__":
    main()
