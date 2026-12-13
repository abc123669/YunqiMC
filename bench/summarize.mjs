// Copyright (c) YunqiMC. Licensed under GPL-3.0-only.
import { createReadStream } from 'node:fs';
import { createInterface } from 'node:readline';

const filename = process.argv[2];
if (!filename) throw new Error('Usage: node summarize.mjs <ticks.csv> [warmupSeconds] [sampleSeconds]');
const warmup = Number(process.argv[3] ?? 0);
const duration = Number(process.argv[4] ?? Infinity);
if (!Number.isFinite(warmup) || warmup < 0 || duration <= 0 || Number.isNaN(duration)) throw new Error('Invalid sampling window');

// Preserve exact nearest-rank percentiles without keeping lines, tick objects,
// or a BigInt timestamp per sample in memory during a long soak.
const lines = createInterface({ input: createReadStream(filename, { encoding: 'utf8' }), crlfDelay: Infinity });
let samples = 0, over50ms = 0, over100ms = 0, lineNumber = 0;
let origin, previous, first, last;
let dropped = null;
let values = new Float64Array(4096);
for await (const line of lines) {
  if (++lineNumber === 1) {
    if (line !== 'tick,monotonic_ns,duration_ms') throw new Error('Not a YunqiBench tick file');
    continue;
  }
  if (dropped !== null) throw new Error('Unexpected data after tick completion footer');
  if (line.startsWith('# dropped=')) {
    const count = line.slice('# dropped='.length);
    if (!/^\d+$/.test(count) || !Number.isSafeInteger(Number(count))) throw new Error('Invalid dropped sample count');
    dropped = Number(count);
    continue;
  }
  if (line.startsWith('#')) continue;
  const fields = line.split(',');
  if (fields.length !== 3 || !/^-?\d+$/.test(fields[0]) || !/^-?\d+$/.test(fields[1]) || !fields[2].trim()) {
    throw new Error(`Invalid tick sample at line ${lineNumber}`);
  }
  const now = BigInt(fields[1]);
  if (previous !== undefined && now <= previous) throw new Error('Tick timestamps must increase');
  previous = now;
  origin ??= now;
  const ms = Number(fields[2]);
  if (!Number.isFinite(ms) || ms < 0) throw new Error('Invalid tick duration');
  const elapsed = Number(now - origin) / 1e9;
  if (elapsed < warmup || elapsed >= warmup + duration) continue;
  if (samples === values.length) {
    const expanded = new Float64Array(2 * values.length);
    expanded.set(values);
    values = expanded;
  }
  first ??= now;
  last = now;
  values[samples++] = ms;
  if (ms > 50) over50ms++;
  if (ms > 100) over100ms++;
}
if (samples < 2) throw new Error('Insufficient tick samples');
const sorted = values.subarray(0, samples).sort();
const pct = p => sorted[Math.ceil(p * samples) - 1];
const measuredSeconds = Number(last - first) / 1e9;
console.log(JSON.stringify({ filename, warmupSeconds: warmup, measuredSeconds, samples, dropped,
  mspt: { p50: pct(0.5), p95: pct(0.95), p99: pct(0.99), max: sorted.at(-1) },
  over50ms, over100ms, observedTicksPerSecond: (samples - 1) / measuredSeconds }, null, 2));
