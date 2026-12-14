# YunqiMC benchmark protocol

The benchmark controller targets an isolated test server, never a production
address by default. Run `npm ci` in `bench`, then set `YUNQIMC_BENCH_PORT`,
`YUNQIMC_BENCH_BOTS` and `YUNQIMC_BENCH_SECONDS` as needed and run
`node run.mjs`. Default target is `127.0.0.1:26651` with one offline test bot.
Inspect each JSONL event log for spawn and disconnect outcomes before treating
the run as valid. An offline test does not establish authenticated login.

Build `:yunqimc-bench-plugin:jar` and place the exact same JAR on the Paper
and YunqiMC test instances. Its CSV contains individual tick durations and
monotonic timestamps. After a clean shutdown run `node bench/summarize.mjs
<ticks.csv> 300 600` to calculate tick duration percentiles after a five-minute
warmup and during a ten-minute measurement window. A missing dropped-sample
footer or nonzero dropped count means the run must be investigated.

Use independent copies of a fixed world; record JDK, flags, server and plugin
hashes, settings, bot version, host load and world fixture hash. Alternate at
least five Paper/YunqiMC paired runs. Keep simulation distance, view distance,
player behavior and all gameplay settings identical. Report raw data and all
failed runs. The client script is an initial connection/movement probe, not yet
a complete survival or Velocity workload.

The first experimental network change remains off by default. A promotion
requires correctness and compatibility tests plus at least 5% improvement in
a preselected primary metric with a paired confidence interval excluding zero,
and no persistent regression exceeding 3% in other key metrics.

On Windows, `python bench/paired.py` creates a frozen fixture and runs five
randomized pairs each for Paper versus YunqiMC with the option off, and for
the option off versus on. Each run uses five bots, five minutes of warmup and
ten minutes of sampling; the full suite requires more than five hours. The
script restricts the server to four logical processors and stops its own test
processes if memory or free disk reserves fall below the configured limits. Its `--warmup`,
`--seconds`, `--pairs` and `--bots` flags support shorter pilot runs; short
runs are not evidence for the promotion criterion. Results, inputs and raw
logs are under the ignored `bench/suite-runs` directory. Run
`python bench/analyze_pairs.py <suite-directory>` only after a suite completes.
The current controller records client events, tick timing, host memory, and
the server process's cumulative CPU time and memory. A test-player arm animation
triggers a response on the server's main thread; the bot records the round-trip
time and timeouts. This includes game scheduling and is not a pure network RTT.
RTT percentiles include timely replies only; timeouts and late replies are
recorded separately in the raw bot event log and the timeout count.

Read the process counters in each `result.json` separately:

- `max_working_set_bytes` and `max_commit_bytes` are the largest **sampled**
  values in the measured window, normally sampled every two seconds.
- `process_peak_working_set_bytes` and `process_peak_commit_bytes` are Windows
  high-water marks from process creation through the last sample. These include
  startup and warmup, can catch peaks between samples, and do **not** cover
  shutdown. Older logs without these fields cannot establish those peaks.
- `resource_samples` and `resource_sample_seconds` describe the observations
  in the window. CPU percent uses cumulative CPU divided by elapsed time,
  relative to one core. The log must span the requested duration. A leading
  sample more than three seconds late or a monitoring gap over 15 seconds
  overlapping the window invalidates the run.

Neither metric is Java heap use or whole-host memory. The standard runs use
`-Xms512M -Xmx1536M`, **not** a 512 MiB process limit. A sampled maximum below
512 MiB is not proof that a server fits that budget.

`python bench/longrun.py` runs the full paired suite, then short 10- and
25-bot load checks and one guarded 24-hour YunqiMC soak with five bots. It stops if any run fails or the resource reserve
is exhausted and writes its stage to the ignored `bench/longrun-status.json`.
The computer must remain running; sleep or shutdown can interrupt the results.
To stop an active test safely, run `powershell -ExecutionPolicy Bypass -File
tools/stop_benchmark.ps1` from the project directory. It targets only the
test bot; the runner then stops its isolated server and marks the run incomplete.
Every longrun has its own `bench/suite-runs/<longrun-id>/status.json` and
four stage directories. Read the supervisor PID and ID from the same
`bench/longrun-status.json` snapshot. From the project directory run:

```text
python tools/monitor_longrun.py <supervisor-pid> bench/suite-runs/<longrun-id>/paired
```

Reports now live only under `dist/longrun/<longrun-id>/`. Do not use older
top-level reports as evidence for a new run. The monitor writes
`benchmark-report.json`, `load-10-report.json`, `load-25-report.json` and
`soak-report.json` as each corresponding subprocess succeeds. Only a final
report-directory `status.json` with `stage: completed` means **all four** were
accepted. Missing or inconsistent evidence, a failed stage or an interrupted
supervisor cannot be rescued by an older load or soak. A PID/ID mismatch
refuses the monitor request rather than updating another run's status.

Checks include the ordered schedule, stage settings, local results, candidate
JAR hash and matching fixture manifests. They detect accidental mixing, not
deliberate tampering. Historical standalone suites can still be analyzed
with `analyze_pairs.py`; the monitor never guesses their longrun membership.

## Offline checks for long-run logs (Python 3.10+, Node 22+)

Run `python3 -m unittest discover -s bench -p 'test_*.py' -v` from the repository
root. This needs no server, test world, npm install or Windows APIs. The tests
generate synthetic CSV/JSONL files, including CRLF, nanosecond boundaries above
JavaScript's safe integer range, invalid data, interrupted runs and respawns.
The longrun tests use fake child processes and temporary result files, including
an older completed soak next to a current run with its soak missing.

Both tick readers stream the log and sort only the selected numeric durations
for exact nearest-rank percentiles. Memory still scales with the selected
sample count, not all input rows as objects. Their windows are **different**:

- `summarize.mjs` selects `[warmup, warmup + duration)` relative to the first
  tick. Its diagnostic output shows `dropped: null` for a missing footer, or
  the reported count. Neither a missing footer nor a positive count is valid
  evidence for a completed run.
- `paired.py` measures the last requested seconds, including both endpoints.
  It requires a final `# dropped=0` and rejects a window more than two seconds
  short. Bot and resource windows are anchored to their own stop timestamp
  and last sample respectively. The local paired controller pins the bot host
  to loopback. Every bot must spawn by the start of the measured window and
  the controller must finish by duration, not by a stop signal.

Both readers reject non-increasing tick timestamps, non-finite or negative
durations and trailing data after the completion footer. Offline replay checks
the reporting tools, not the server's memory usage or tick rate.

## Isolated palette allocation check (JDK 21, Python 3.10+)

This compares **palette method allocations**. It does not start a server,
read or modify a world, time a tick, or estimate total memory or player capacity.
Use a clean directory for Paper; do not point this at a running installation.

1. Download the official [Paper 1.21.11 build 132](https://fill.papermc.io/v3/projects/paper/versions/1.21.11/builds/132)
   server JAR as `run/paper/paper-1.21.11-132.jar`. Verify its SHA-256 against
   the build metadata before running it. This is upstream `c5eb0790f199`.
2. Apply patches and compile the candidate, then extract the pinned Paper classes
   and libraries in patch-only mode. Paperclip may download the Mojang JAR.
   Run from the repository root (POSIX shell):
   ```sh
   ./gradlew applyAllPatches
   ./gradlew :yunqimc-server:yunqiTest --tests dev.yunqimc.server.chunk.PalettePackingTest
   (cd run/paper && java -Dpaperclip.patchonly=true -jar paper-1.21.11-132.jar)
   python3 bench/palette/compare.py --paper run/paper \
     --classes yunqimc-server/build/classes/java/main \
     --out build/palette-comparison --pairs 5
   ```
   Use a new output directory for each run. The script verifies both pinned
   JARs and all libraries from the Paperclip manifest. It loads only the candidate
   `PalettedContainer.class` ahead of the same Paper runtime, not a second server.
   Each JVM reports the actual class digest; identical classes, missing observations
   and mismatching output digests fail the comparison.

The fixtures use synthetic IDs in descending cyclic order: 4,096 block positions
with a 32,768-entry registry, or 64 biome positions with a 128-entry registry.
They include zero-bit storage, ordinary local palettes, the first global sizes
and entirely distinct sections. A section's stored bit width, ordered palette
IDs, presence of storage and every packed word are hashed outside the timed loop.
These are **not** hashes of complete region files. The verifier checks every run
against [golden.csv](../bench/palette/golden.csv), captured independently from
the official Mojang 1.21.11 server classes (bundler SHA-256
`f83b8e093865806f931c7e34aae41b177d4c076335263dd124c75d6d65dd1726`).
The `output_sha256` input is big-endian: stored width and palette length as two int32s,
each ordered registry ID as int32, a one-byte storage-present flag, then the
stored int64s. The separate `nbt_sha256` covers the uncompressed binary palette
compound written by `NbtIo.write`, using `codecRW`, `NbtOps` and `Codec.INT` for
synthetic registry IDs. These fixtures are version-specific; recheck the vanilla
output instead of copying candidate output when upgrading.

The primary metrics are current-thread bytes allocated per `pack()` and
`unpack()` call via the HotSpot management bean, not retained heap. The read
loop reuses an immutable list and the packed words, and includes a fresh stream
and input wrapper for each decode. All positions are checked for identity and
the NBT is encoded outside the measured loops. Each fresh JVM warms all shapes,
then executes 800 warm-up and 1,600 measured calls **per method per shape**.
Order alternates by pair. Raw CSV and class hashes are kept alongside
`summary.json`; compare medians per shape, not a weighted server-wide estimate.
Raw wall time includes VM and host noise and is diagnostic only. Use the full
paired suite above for any server-level conclusion.

### Fresh-section edits against the actual block registry

To compare construction and edits rather than serialization, use the same
verified Paper and candidate directories and a separate, new output path:

```sh
python3 bench/palette/compare.py --edits --paper run/paper \
  --classes yunqimc-server/build/classes/java/main \
  --out build/section-edit-comparison --pairs 5
```

This initializes 1.21.11's built-in registries in a fresh JVM for each arm.
It uses real `BlockState` objects but synthetic 4,096-position sections, not
an active world, a network connection or a server tick loop. The probe checks
the registry size, storage width, replaced values and final contents. Each
observation includes constructing a new section and using `getAndSet` at a
rotating offset. It is **not** the cost of editing an existing loaded chunk.

- `same` sets air to air (no resize); `first` changes one air position to
  stone; `preset` replaces stone with redstone wire with two preset values.
- `partial` and `full` change 64 or 4,096 air positions to stone.
- `mixed` changes 257 positions to distinct registry states. The same edits
  are repeated in `mixed_after_pack` after one untimed `pack` on that thread.

The main edit metric is current-thread CPU nanoseconds per **whole section
operation**. Wall time and bytes allocated per operation are retained to help
interpret variation. Initialization and validation are outside the timed loops.
Compare the raw pairs as well as medians, including the no-resize control:
JIT and host variation can dominate short operations. Do not extrapolate
these results to TPS, player counts, server RSS or redstone timing.

## Offline region and packet compatibility (JDK 21)

[ChunkArchiveProbe](../bench/chunk/ChunkArchiveProbe.java) loads the bundled server data pack,
tags and world-generation registries. It never starts the game server, connects a client or
accepts the EULA. **Use only fresh, disposable directories.** RegionFile opens files for
writing even for a read check. Never pass in or copy an existing world.

The fixture contains four chunks in one negative-X region, with sections Y = -4 through 19.
It covers all 29,671 block states and 65 registered biomes, palette boundaries, stale
palettes overwritten with air, fluids or redstone components, and synthetic layers.
Each reader checks the region after close/reopen, NBT equality by tag (compound key order
is not significant), section coordinates, block state and biome identity at every position,
and exact packet bytes. It also decodes biome-only updates onto an existing section.
The in-memory chunk-with-light envelope has empty heightmaps, light masks and block entity
lists; there is no lighting computation, gameplay, network transport or player data.
Paper's full `SerializableChunkData.parse` needs a live `ServerLevel`; the offline reader
uses the block and biome codecs from the same `PalettedContainerFactory` instead.

For a class-level comparison, first run the pinned Paper allocation check above.
This POSIX example uses the same verified JARs and its single-class overlay.
Keep all classpath entries absolute. A full server artifact is a separate test.

```sh
set -eu
repo="$PWD"
paper="$repo/run/paper"
base="$paper/versions/1.21.11/paper-1.21.11.jar:$(find "$paper/libraries" -name '*.jar' | sort | paste -sd: -)"
candidate="$repo/build/palette-comparison/overlay:$base"
test -f "$repo/build/palette-comparison/overlay/net/minecraft/world/level/chunk/PalettedContainer.class"
lab=$(mktemp -d)
javac -proc:none -cp "$base" -d "$lab/classes" bench/chunk/ChunkArchiveProbe.java
run() {
  mkdir "$lab/$1"
  if [ "$3" = read ]; then cp -R "$lab/$4/fixture" "$lab/$1/"; fi
  (cd "$lab/$1" && java -Xmx512m -XX:ActiveProcessorCount=2 -Djava.awt.headless=true \
    -cp "$lab/classes:$2" ChunkArchiveProbe "$3" && cat receipt.txt)
}
run paper "$base" write
run candidate "$candidate" write
run paper-self "$base" read paper
run candidate-self "$candidate" read candidate
run paper-from-candidate "$base" read candidate
run candidate-from-paper "$candidate" read paper
```

A successful run writes a new receipt for each process: mode, chunks, sections, total
packet bytes and SHA-256 over the eight packet bodies in fixture order. Each reader
reconstructs the expected data locally; an absent or altered region or packet fails.
Region file timestamps are not deterministic. These checks do not establish whole-world
compatibility or any throughput, memory or tick-rate improvement.

### Check a complete Paperclip build, not a class overlay

Use JDK 21 and Python 3.10+. Only run trusted local builds. This checks the full
extracted server, API and listed libraries for each JVM, without reusing Paper's
libraries on the YunqiMC side. It is not a signature or a substitute for trusted
provenance. The JAR embeds an abbreviated Git revision, so only that prefix can
be matched to the supplied full commit. Build from a clean checkout.

Prepare Paper #132 as in the allocation check above. For a local candidate, run
`./gradlew applyAllPatches`, then `./gradlew createMojmapPaperclipJar`. From the
repository root, with a new, isolated candidate directory:

```sh
set -eu
clip=yunqimc-server/build/libs/yunqimc-paperclip-1.21.11-R0.1-SNAPSHOT-mojmap.jar
digest=$(sha256sum "$clip" | cut -d ' ' -f 1)
commit=$(git rev-parse HEAD)
mkdir run/candidate
cp "$clip" run/candidate/yunqimc.jar
if [ -f run/paper/cache/mojang_1.21.11.jar ]; then
  mkdir run/candidate/cache
  cp run/paper/cache/mojang_1.21.11.jar run/candidate/cache/
fi
(cd run/candidate && java -Dpaperclip.patchonly=true -jar yunqimc.jar -v)
python3 bench/chunk/verify_build.py \
  --paper run/paper/paper-1.21.11-132.jar --yunqi run/candidate/yunqimc.jar \
  --sha256 "$digest" --commit "$commit" --out build/chunk-verification
```

Patch-only preparation may download Mojang's original JAR. The verifier itself
uses no download step. For an existing staged artifact, use its previously
recorded SHA-256 and original build commit, not the current checkout's HEAD.
The script checks the version patch, output and all dependency hashes, then
uses the print-version-only `-v` branch and checks the loaded server/API class
sources, brand, Paper compatibility, YunqiMC API implementation and palette class
hash. It refuses identical Paper/candidate palette classes. It writes a fresh
`summary.json` only after the two writers and four reader combinations pass.
Do not publish the working directories: they contain local classpaths and
generated fixtures.

The fixed packet reference for this 1.21.11 fixture is 533,506 bytes, SHA-256
`1f4ccfecd46ce7d6c0fd15fb0dad02392ef0a3eb47cb545f376c29950aeee45f`.
This is the same chunk/biome sequence produced by the official Mojang server
classes in an offline run, not a hash of a compressed region. Recheck the
reference independently before changing the fixture or version. The package
gate's isolated metadata and rejection tests use only Python:

```sh
python3 -m unittest discover -s bench/chunk -p 'test_*.py' -v
```
