/* Copyright (c) YunqiMC. Licensed under GPL-3.0-only. */
import com.sun.management.ThreadMXBean;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/** Isolated pack() allocation probe. No server, worlds, network or EULA changes. */
public final class PaletteProbe {
    private static volatile Object sink;
    private static final int WARMUP = 800;
    private static final int OPERATIONS = 1600;

    public static void main(String[] args) throws Exception {
        final var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (bean == null || !bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter unavailable");
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        try (var in = PalettedContainer.class.getResourceAsStream("PalettedContainer.class")) {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
            System.err.println("PalettedContainer.class sha256: " + HexFormat.of().formatHex(digest));
        }
        System.out.println("kind,distinct,registry,live_bits,stored_bits,iterations,bytes_per_pack,ns_per_pack,output_sha256");
        runCases(bean, false);
        runCases(bean, true);
    }

    private static void runCases(ThreadMXBean bean, boolean measure) throws Exception {
        for (final boolean blocks : new boolean[] {true, false}) {
            final int registrySize = blocks ? 32768 : 128;
            final IdMapper<Object> ids = new IdMapper<>(registrySize);
            for (int i = 0; i < registrySize; ++i) ids.add(new Object());
            final Strategy<Object> strategy = blocks ? Strategy.createForBlockStates(ids) : Strategy.createForBiomes(ids);
            final int[] counts = blocks ? new int[] {1, 16, 256, 257, 4096} : new int[] {1, 8, 9, 64};
            for (final int count : counts) {
                final int side = blocks ? 16 : 4;
                final PalettedContainer<Object> section = new PalettedContainer<>(ids.byId(registrySize - 1), strategy, null);
                for (int i = 0; i < strategy.entryCount(); ++i) {
                    section.set(i % side, i / (side * side), i / side % side, ids.byId(registrySize - 1 - i % count));
                }
                for (int i = 0; i < WARMUP; ++i) sink = section.pack(strategy);
                if (!measure) continue; // Prime both strategies and all palette shapes before sampling.
                final long startBytes = bean.getCurrentThreadAllocatedBytes();
                final long start = System.nanoTime();
                for (int i = 0; i < OPERATIONS; ++i) sink = section.pack(strategy);
                final long nanos = System.nanoTime() - start;
                final long bytes = bean.getCurrentThreadAllocatedBytes() - startBytes;
                if (startBytes < 0 || bytes <= 0) throw new IllegalStateException("Invalid allocation measurement");

                final var packed = section.pack(strategy);
                if (packed.paletteEntries().size() != count) throw new AssertionError("Wrong palette size");
                final var sha = MessageDigest.getInstance("SHA-256");
                try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), sha))) {
                    output.writeInt(packed.bitsPerEntry());
                    output.writeInt(packed.paletteEntries().size());
                    for (final Object value : packed.paletteEntries()) output.writeInt(ids.getId(value));
                    output.writeBoolean(packed.storage().isPresent());
                    if (packed.storage().isPresent()) {
                        for (final long word : packed.storage().get().toArray()) output.writeLong(word);
                    }
                }
                System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%.2f,%.2f,%s%n",
                    blocks ? "blocks" : "biomes", count, registrySize, section.bitsPerEntry(), packed.bitsPerEntry(),
                    OPERATIONS, (double) bytes / OPERATIONS, (double) nanos / OPERATIONS, HexFormat.of().formatHex(sha.digest()));
            }
        }
    }
}
