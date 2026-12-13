/* Copyright (c) YunqiMC. Licensed under GPL-3.0-only. */
import com.mojang.serialization.Codec;
import com.sun.management.ThreadMXBean;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.LongStream;
import net.minecraft.core.IdMapper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO.PackedData;
import net.minecraft.world.level.chunk.Strategy;

/** Isolated pack() and unpack() allocation probe. No server, worlds, network or EULA changes. */
public final class PaletteProbe {
    private static volatile Object sink;
    private static final int WARMUP = 800;
    private static final int OPERATIONS = 1600;

    private record ReadFixture(Strategy<Object> strategy, Object fallback, List<Object> entries, long[] words, int bits) {
        PalettedContainer<Object> decode() {
            // The codec returns an immutable entry list. Only the stream must be fresh each time.
            Optional<LongStream> storage = words == null ? Optional.empty() : Optional.of(Arrays.stream(words));
            return PalettedContainer.unpack(strategy, new PackedData<>(entries, storage, bits), fallback, null).getOrThrow();
        }
    }

    public static void main(String[] args) throws Exception {
        final var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (bean == null || !bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counter unavailable");
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        try (var in = PalettedContainer.class.getResourceAsStream("PalettedContainer.class")) {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
            System.err.println("PalettedContainer.class sha256: " + HexFormat.of().formatHex(digest));
        }
        System.out.println("kind,distinct,registry,live_bits,stored_bits,iterations,bytes_per_pack,ns_per_pack,bytes_per_unpack,ns_per_unpack,output_sha256,nbt_sha256");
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
                final var packed = section.pack(strategy);
                if (packed.paletteEntries().size() != count) throw new AssertionError("Wrong palette size");
                final var input = new ReadFixture(strategy, ids.byId(0), List.copyOf(packed.paletteEntries()),
                    packed.storage().map(LongStream::toArray).orElse(null), packed.bitsPerEntry());
                final var decoded = input.decode();
                for (int i = 0; i < strategy.entryCount(); ++i) {
                    if (section.get(i) != decoded.get(i)) throw new AssertionError("Value mismatch at " + i);
                }
                for (int i = 0; i < WARMUP; ++i) sink = section.pack(strategy);
                for (int i = 0; i < WARMUP; ++i) sink = input.decode();
                if (!measure) continue; // Prime both strategies and all palette shapes before sampling.
                final long startBytes = bean.getCurrentThreadAllocatedBytes();
                final long start = System.nanoTime();
                for (int i = 0; i < OPERATIONS; ++i) sink = section.pack(strategy);
                final long nanos = System.nanoTime() - start;
                final long bytes = bean.getCurrentThreadAllocatedBytes() - startBytes;
                if (startBytes < 0 || bytes <= 0) throw new IllegalStateException("Invalid allocation measurement");

                final long readStartBytes = bean.getCurrentThreadAllocatedBytes();
                final long readStart = System.nanoTime();
                for (int i = 0; i < OPERATIONS; ++i) sink = input.decode();
                final long readNanos = System.nanoTime() - readStart;
                final long readBytes = bean.getCurrentThreadAllocatedBytes() - readStartBytes;
                if (readStartBytes < 0 || readBytes <= 0) throw new IllegalStateException("Invalid allocation measurement");

                final var sha = MessageDigest.getInstance("SHA-256");
                try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), sha))) {
                    output.writeInt(packed.bitsPerEntry());
                    output.writeInt(packed.paletteEntries().size());
                    for (final Object value : packed.paletteEntries()) output.writeInt(ids.getId(value));
                    output.writeBoolean(packed.storage().isPresent());
                    if (input.words() != null) {
                        for (final long word : input.words()) output.writeLong(word);
                    }
                }
                // Check binary palette NBT using synthetic registry IDs, outside both measured loops.
                final var nbtSha = MessageDigest.getInstance("SHA-256");
                final Codec<Object> idsCodec = Codec.INT.xmap(ids::byId, ids::getId);
                final var codec = PalettedContainer.codecRW(idsCodec, strategy, ids.byId(0), null);
                final var tag = (CompoundTag) codec.encodeStart(NbtOps.INSTANCE, section).getOrThrow();
                try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), nbtSha))) {
                    NbtIo.write(tag, output);
                }
                System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.2f,%s,%s%n",
                    blocks ? "blocks" : "biomes", count, registrySize, section.bitsPerEntry(), packed.bitsPerEntry(),
                    OPERATIONS, (double) bytes / OPERATIONS, (double) nanos / OPERATIONS,
                    (double) readBytes / OPERATIONS, (double) readNanos / OPERATIONS,
                    HexFormat.of().formatHex(sha.digest()), HexFormat.of().formatHex(nbtSha.digest()));
            }
        }
    }
}
