/* Copyright (c) YunqiMC. Licensed under GPL-3.0-only. */
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/** Fresh, in-memory sections using the actual block registry. No server, clients or world. */
public final class SectionEditProbe {
    private static volatile PalettedContainer<BlockState> sink;
    private static final int MASK = 4095;

    private record Scenario(String label, BlockState initial, BlockState[] edits, BlockState[] presets, int operations) {
        PalettedContainer<BlockState> apply(Strategy<BlockState> strategy, int offset) {
            final var section = new PalettedContainer<>(initial, strategy, presets);
            for (int i = 0; i < edits.length; ++i) {
                final int pos = (offset + i) & MASK;
                final var previous = section.getAndSet(pos & 15, pos >>> 8, (pos >>> 4) & 15, edits[i]);
                if (previous != initial) throw new AssertionError("Unexpected replaced value at " + pos);
            }
            return section;
        }

        int verify(Strategy<BlockState> strategy) {
            final int offset = 4091;
            final var section = apply(strategy, offset);
            for (int pos = 0; pos <= MASK; ++pos) {
                int i = (pos - offset) & MASK;
                if (section.get(pos) != (i < edits.length ? edits[i] : initial)) throw new AssertionError(label + "/" + pos);
            }
            return section.bitsPerEntry();
        }
    }

    public static void main(String[] args) throws Exception {
        // Bootstrap redirects stdout. Keep test results separate from the game's console.
        final var csv = System.out;
        final var diagnostics = System.err;
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (bean == null || !bean.isThreadAllocatedMemorySupported() || !bean.isCurrentThreadCpuTimeSupported()) {
            throw new IllegalStateException("Missing HotSpot thread metrics");
        }
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        if (!bean.isThreadCpuTimeEnabled()) bean.setThreadCpuTimeEnabled(true);
        try (var in = PalettedContainer.class.getResourceAsStream("PalettedContainer.class")) {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
            diagnostics.println("PalettedContainer.class sha256: " + HexFormat.of().formatHex(digest));
        }
        final var ids = Block.BLOCK_STATE_REGISTRY;
        final var strategy = Strategy.createForBlockStates(ids);
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState wire = Blocks.REDSTONE_WIRE.defaultBlockState();
        final BlockState[] partial = new BlockState[64];
        final BlockState[] full = new BlockState[4096];
        final BlockState[] mixed = new BlockState[257];
        java.util.Arrays.fill(partial, stone);
        java.util.Arrays.fill(full, stone);
        for (int i = 0; i < mixed.length; ++i) mixed[i] = ids.byId(i + 1);

        final Scenario[] cases = {
            new Scenario("same", air, new BlockState[] {air}, null, 100000),
            new Scenario("first", air, new BlockState[] {stone}, null, 40000),
            new Scenario("preset", stone, new BlockState[] {wire}, new BlockState[] {air, Blocks.DIRT.defaultBlockState()}, 20000),
            new Scenario("partial", air, partial, null, 20000),
            new Scenario("full", air, full, null, 1000),
            new Scenario("mixed", air, mixed, null, 1000),
            new Scenario("mixed_after_pack", air, mixed, null, 1000)
        };
        csv.println("case,registry,edits,live_bits,iterations,bytes_per_section,cpu_ns_per_section,wall_ns_per_section");
        for (int pass = 0; pass < 2; ++pass) {
            for (final Scenario scenario : cases) {
                if (scenario.label().equals("mixed_after_pack")) {
                    if (pass == 0) continue; // Do not prime the pool before measuring ordinary edits.
                    sink.pack(strategy); // Same operation in both arms, outside the measured loop.
                }
                final int bits = scenario.verify(strategy);
                final int calls = scenario.operations();
                for (int i = 0; i < calls / 2; ++i) sink = scenario.apply(strategy, i);
                if (pass == 0) continue;
                final long startBytes = bean.getCurrentThreadAllocatedBytes();
                final long startCpu = bean.getCurrentThreadCpuTime();
                final long start = System.nanoTime();
                for (int i = 0; i < calls; ++i) sink = scenario.apply(strategy, i);
                final long wall = System.nanoTime() - start;
                final long cpu = bean.getCurrentThreadCpuTime() - startCpu;
                final long bytes = bean.getCurrentThreadAllocatedBytes() - startBytes;
                if (startBytes < 0 || startCpu < 0 || cpu <= 0 || bytes <= 0 || wall <= 0) throw new AssertionError();
                csv.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%.2f,%.2f,%.2f%n", scenario.label(), ids.size(),
                    scenario.edits().length, bits, calls, (double) bytes / calls, (double) cpu / calls, (double) wall / calls);
            }
        }
    }
}
