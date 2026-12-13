/* Copyright (c) YunqiMC. Licensed under GPL-3.0-only. */
package dev.yunqimc.server.chunk;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Codec;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import net.minecraft.core.IdMap;
import net.minecraft.core.IdMapper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO.PackedData;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.Test;

class PalettePackingTest {
    // Deliberately equal but non-identical values: palette IDs are identity-based.
    private record Value(int group) {}
    private static final IdMapper<Value> IDS = registry();
    private static final Strategy<Value> BLOCKS = Strategy.createForBlockStates(IDS);
    private static final Strategy<Value> BIOMES = Strategy.createForBiomes(IDS);

    private static IdMapper<Value> registry() {
        final IdMapper<Value> ids = new IdMapper<>();
        for (int i = 0; i < 32768; ++i) ids.add(new Value(i & 31));
        return ids;
    }

    @Test void singleValuesAreDetachedMutableAndRoundTripWithPresets() {
        for (final Strategy<Value> strategy : List.of(BLOCKS, BIOMES)) {
            final Value first = IDS.byId(32767);
            final Value[] presets = strategy == BLOCKS ? new Value[] {IDS.byId(12), IDS.byId(13)} : null;
            final PalettedContainer<Value> section = new PalettedContainer<>(first, strategy, presets);
            final PackedData<Value> packed = section.pack(strategy);
            assertEquals(0, packed.bitsPerEntry());
            assertTrue(packed.storage().isEmpty());
            assertSame(first, packed.paletteEntries().getFirst());
            packed.paletteEntries().clear();
            assertSame(first, section.get(0));
            assertEncoding(section, strategy, presets);
            section.set(0, 0, 0, IDS.byId(15));
            assertEncoding(section, strategy, presets);
            section.set(0, 0, 0, first);
            // A single distinct value in expanded storage must not mean "palette slot zero".
            for (int i = 0; i < strategy.entryCount(); ++i) set(section, strategy, i, IDS.byId(12));
            assertTrue(section.bitsPerEntry() > 0);
            assertEncoding(section, strategy, presets);
        }
    }

    @Test void firstEditOfUniformSectionsPreservesAllOtherPositionsAndPresets() {
        for (final var strategy : List.of(BLOCKS, BIOMES)) {
            final int side = strategy == BLOCKS ? 16 : 4;
            final int size = strategy.entryCount();
            for (final int index : new int[] {0, size / 2, size - 1}) {
                final Value initial = IDS.byId(30000);
                final Value next = IDS.byId(30032); // Equal, but a different registry identity.
                final Value[] presets = strategy == BLOCKS && index == 0
                    ? new Value[] {IDS.byId(1), IDS.byId(2)} : null;
                final var section = new PalettedContainer<>(initial, strategy, presets);
                final int x = index % side;
                final int y = index / (side * side);
                final int z = index / side % side;
                assertSame(initial, section.getAndSet(x, y, z, initial));
                assertEquals(0, section.bitsPerEntry());
                assertSame(initial, section.getAndSet(x, y, z, next));
                assertEquals(strategy == BIOMES ? 1 : presets == null ? 4 : 5, section.bitsPerEntry());
                final var palette = section.data.palette();
                assertSame(initial, palette.valueFor(0));
                if (presets != null) {
                    assertSame(presets[0], palette.valueFor(1));
                    assertSame(presets[1], palette.valueFor(2));
                }
                for (int i = 0; i < size; ++i) assertSame(i == index ? next : initial, section.get(i));
                assertEncoding(section, strategy, presets);
                final var copy = section.copy();
                assertSame(next, section.getAndSetUnchecked(x, y, z, initial));
                assertSame(next, copy.get(index));
                assertEncoding(section, strategy, presets);
            }
        }
    }

    @Test void localResizeCompactsStaleEntriesInFirstUseOrder() {
        for (int bits = 4; bits <= 7; ++bits) {
            final int capacity = 1 << bits;
            final var section = new PalettedContainer<>(IDS.byId(0), BLOCKS, null);
            for (int i = 1; i < capacity; ++i) set(section, BLOCKS, i, IDS.byId(i));
            final int used = capacity - 4;
            for (int i = 0; i < BLOCKS.entryCount(); ++i) set(section, BLOCKS, i, IDS.byId(used - i % used));
            assertEquals(capacity, section.data.palette().getSize());
            section.pack(BLOCKS); // The resize can reuse an idle scratch slot on this thread.
            final int last = BLOCKS.entryCount() - 1;
            set(section, BLOCKS, last, IDS.byId(31000));
            assertEquals(bits + 1, section.bitsPerEntry());
            final var palette = section.data.palette();
            assertEquals(used + 1, palette.getSize());
            for (int i = 0; i < used; ++i) assertSame(IDS.byId(used - i), palette.valueFor(i));
            assertSame(IDS.byId(31000), palette.valueFor(used));
            for (int i = 0; i < last; ++i) assertSame(IDS.byId(used - i % used), section.get(i));
            assertSame(IDS.byId(31000), section.get(last));
            assertEncoding(section, BLOCKS, null);
        }
    }

    @Test void resizeNeverSkipsCustomPaletteOrGlobalRegistryCallbacks() {
        final class ObservedPalette extends SingleValuePalette<Value> {
            int reads;
            ObservedPalette() { super(List.of(IDS.byId(0))); }
            @Override public Value valueFor(int index) {
                ++this.reads;
                return super.valueFor(index);
            }
        }
        final var observed = new ObservedPalette();
        final var local = new PalettedContainer<>(IDS.byId(0), BLOCKS, null);
        local.data = new PalettedContainer.Data<>(local.data.configuration(), local.data.storage(), observed);
        assertEquals(1, local.onResize(4, IDS.byId(1)));
        assertEquals(BLOCKS.entryCount(), observed.reads);
        assertEncoding(local, BLOCKS, null);

        final class Registry implements IdMap<Value> {
            int writes;
            @Override public int getId(Value value) { ++this.writes; return IDS.getId(value); }
            @Override public int size() { return IDS.size(); }
            @Override public Iterator<Value> iterator() { return IDS.iterator(); }
            @Override public Value byId(int index) { return IDS.byId(index); }
        }
        final var registry = new Registry();
        final var strategy = Strategy.createForBlockStates(registry);
        final var global = new PalettedContainer<>(IDS.byId(32), strategy, null);
        assertEquals(2, global.onResize(9, IDS.byId(2)));
        assertEquals(BLOCKS.entryCount() + 1, registry.writes);
        for (int i = 0; i < BLOCKS.entryCount(); ++i) assertSame(IDS.byId(32), global.get(i));
    }

    @Test void livePalettesRemainReadableAndKeepBufferLengthsAcrossResizes() {
        for (final var strategy : List.of(BLOCKS, BIOMES)) {
            final int[] counts = strategy == BLOCKS ? new int[] {2, 16, 17, 33, 129, 257} : new int[] {2, 4, 8, 9};
            for (final int count : counts) {
                final Value[] presets = strategy == BLOCKS && count == 2 ? new Value[] {IDS.byId(5), IDS.byId(6)} : null;
                final var section = new PalettedContainer<>(IDS.byId(0), strategy, presets);
                for (int i = 1; i < count; ++i) set(section, strategy, i, IDS.byId(i));
                final var buffer = new FriendlyByteBuf(Unpooled.buffer());
                try {
                    section.write(buffer, null, 0);
                    assertEquals(section.getSerializedSize(), buffer.readableBytes());
                    final byte[] expected = ByteBufUtil.getBytes(buffer);
                    final var decoded = new PalettedContainer<>(IDS.byId(0), strategy, presets);
                    decoded.read(buffer);
                    assertEquals(0, buffer.readableBytes());
                    for (int i = 0; i < strategy.entryCount(); ++i) assertSame(section.get(i), decoded.get(i));
                    buffer.clear();
                    decoded.write(buffer, null, 0);
                    assertArrayEquals(expected, ByteBufUtil.getBytes(buffer));
                } finally {
                    buffer.release();
                }
            }
        }
    }

    @Test void blockStatesKeepFirstSeenOrderAndPackedWordsAcrossWidths() {
        checkWidths(BLOCKS, 2, 15, 16, 17, 31, 32, 33, 63, 64, 65, 127, 128, 129, 255, 256, 257,
            511, 512, 513, 1023, 1024, 1025, 2047, 2048, 2049, 4095, 4096);
    }

    @Test void biomesKeepFirstSeenOrderAndPackedWordsAcrossWidths() {
        checkWidths(BIOMES, 2, 3, 4, 5, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64);
    }

    @Test void rejectsMismatchedOrMissingStorageOnRead() {
        final List<Value> pair = List.of(IDS.byId(0), IDS.byId(1));
        final PackedData<Value> wrongBits = new PackedData<>(pair, Optional.of(LongStream.of(1L)), 3);
        final PackedData<Value> missing = new PackedData<>(pair, Optional.empty(), 4);
        for (final PackedData<Value> invalid : List.of(wrongBits, missing)) {
            assertTrue(PalettedContainer.unpack(BLOCKS, invalid, pair.getFirst(), null).error().isPresent());
        }
    }

    private static PackedData<Value> stored(final List<Value> entries, final int bits, final int[] indices) {
        final SimpleBitStorage data = new SimpleBitStorage(bits, indices.length, indices);
        return new PackedData<>(entries, Optional.of(LongStream.of(data.getRaw())), bits);
    }

    @Test void globalDecodeRespectsStoredOrderAndRepeatedEntries() {
        for (final var strategy : List.of(BLOCKS, BIOMES)) {
            final int count = strategy == BLOCKS ? 257 : 9;
            final int bits = strategy == BLOCKS ? 9 : 4;
            final List<Value> entries = new ArrayList<>();
            for (int i = 0; i < count; ++i) entries.add(IDS.byId(32000 - i));
            entries.set(4, entries.getFirst());
            final int[] indices = new int[strategy.entryCount()];
            for (int i = 0; i < indices.length; ++i) indices[i] = i % count;
            for (final var input : List.of(entries, List.copyOf(entries), new LinkedList<>(entries))) {
                final var decoded = PalettedContainer.unpack(strategy, stored(input, bits, indices), IDS.byId(0), null).getOrThrow();
                for (int i = 0; i < indices.length; ++i) assertSame(entries.get(indices[i]), decoded.get(i));
            }
        }
    }

    @Test void invalidGlobalIndicesAndLengthsKeepPaperFailures() {
        final List<Value> entries = new ArrayList<>();
        for (int i = 0; i < 257; ++i) entries.add(IDS.byId(i));
        final int[] indices = new int[BLOCKS.entryCount()];
        indices[indices.length - 1] = 257;
        assertThrows(MissingPaletteEntryException.class,
            () -> PalettedContainer.unpack(BLOCKS, stored(entries, 9, indices), IDS.byId(0), null));
        entries.set(256, null);
        indices[indices.length - 1] = 256;
        assertThrows(MissingPaletteEntryException.class,
            () -> PalettedContainer.unpack(BLOCKS, stored(entries, 9, indices), IDS.byId(0), null));
        entries.set(256, IDS.byId(256));
        final var truncated = new PackedData<>(entries, Optional.of(LongStream.of(0L)), 9);
        assertTrue(PalettedContainer.unpack(BLOCKS, truncated, IDS.byId(0), null).error().isPresent());
    }

    @Test void globalDecodePreservesRegistryCallbacksAndSurvivesReentry() {
        final class Registry implements IdMap<Value> {
            int lookups;
            Runnable callback;

            @Override public int getId(Value value) {
                ++this.lookups;
                if (this.callback != null) {
                    final Runnable action = this.callback;
                    this.callback = null;
                    action.run();
                }
                return IDS.getId(value);
            }
            @Override public int size() { return IDS.size(); }
            @Override public Iterator<Value> iterator() { return IDS.iterator(); }
            @Override public Value byId(int index) { return IDS.byId(index); }
        }
        final Registry registry = new Registry();
        final Strategy<Value> strategy = Strategy.createForBlockStates(registry);
        final List<Value> entries = new ArrayList<>();
        for (int i = 0; i < 257; ++i) entries.add(IDS.byId(31000 - i));
        final int[] indices = new int[BLOCKS.entryCount()];
        for (int i = 0; i < indices.length; ++i) indices[i] = (i / 2) % entries.size();
        registry.callback = () -> { throw new IllegalStateException("interrupted lookup"); };
        assertThrows(IllegalStateException.class,
            () -> PalettedContainer.unpack(strategy, stored(entries, 9, indices), IDS.byId(0), null));
        final var other = filled(BLOCKS, 512);
        registry.lookups = 0;
        registry.callback = () -> PalettedContainer.unpack(BLOCKS, other.pack(BLOCKS), IDS.byId(0), null).getOrThrow();
        final var decoded = PalettedContainer.unpack(strategy, stored(entries, 9, indices), IDS.byId(0), null).getOrThrow();
        assertNull(registry.callback);
        assertEquals(indices.length / 2, registry.lookups);
        for (int i = 0; i < indices.length; ++i) assertSame(entries.get(indices[i]), decoded.get(i));
    }

    @Test void binaryNbtCodecRoundTripAcrossPaletteThresholds() throws IOException {
        final Codec<Value> ids = Codec.INT.xmap(IDS::byId, IDS::getId);
        for (final var strategy : List.of(BLOCKS, BIOMES)) {
            final var codec = PalettedContainer.codecRW(ids, strategy, IDS.byId(0), null);
            final int[] counts = strategy == BLOCKS ? new int[] {1, 16, 256, 257, 4096} : new int[] {1, 8, 9, 64};
            for (final int count : counts) {
                final var section = filled(strategy, count);
                final CompoundTag tag = (CompoundTag) codec.encodeStart(NbtOps.INSTANCE, section).getOrThrow();
                final var buffer = new ByteArrayOutputStream();
                try (var out = new DataOutputStream(buffer)) {
                    NbtIo.write(tag, out);
                }
                try (var in = new DataInputStream(new ByteArrayInputStream(buffer.toByteArray()))) {
                    final var decoded = codec.parse(NbtOps.INSTANCE, NbtIo.read(in)).getOrThrow();
                    assertEquals(0, in.available());
                    for (int i = 0; i < strategy.entryCount(); ++i) assertSame(section.get(i), decoded.get(i));
                }
            }
        }
    }

    @Test void nestedAndFailedPacksCannotCorruptLaterPacks() {
        final class CallbackRegistry implements IdMap<Value> {
            private Runnable onLookup;

            @Override public int getId(Value value) { return IDS.getId(value); }
            @Override public int size() { return IDS.size(); }
            @Override public Iterator<Value> iterator() { return IDS.iterator(); }
            @Override public Value byId(int id) {
                if (this.onLookup != null) {
                    final Runnable action = this.onLookup;
                    this.onLookup = null;
                    action.run();
                }
                return IDS.byId(id);
            }
        }

        final CallbackRegistry registry = new CallbackRegistry();
        final Strategy<Value> strategy = Strategy.createForBlockStates(registry);
        final PalettedContainer<Value> outer = filled(strategy, 301);
        final PalettedContainer<Value> nested = filled(BLOCKS, 11);
        assertEncoding(outer, strategy, null);
        registry.onLookup = () -> nested.pack(BLOCKS);
        assertEncoding(outer, strategy, null);
        assertNull(registry.onLookup);
        registry.onLookup = () -> { throw new IllegalStateException("interrupted lookup"); };
        assertThrows(IllegalStateException.class, () -> outer.pack(strategy));
        assertEncoding(outer, strategy, null);
    }

    @Test void customStorageCannotRetainAnotherSectionsIndices() {
        final PalettedContainer<Value> first = filled(BLOCKS, 11);
        final var data = first.data;
        final class CapturingStorage extends SimpleBitStorage {
            private int[] captured;
            CapturingStorage() {
                super(data.storage().getBits(), data.storage().getSize(), data.storage().getRaw().clone());
            }
            @Override public void unpack(int[] output) {
                super.unpack(output);
                this.captured = output;
            }
        }
        final CapturingStorage storage = new CapturingStorage();
        first.data = new PalettedContainer.Data<>(data.configuration(), storage, data.palette());
        first.pack(BLOCKS);
        final int[] before = storage.captured.clone();
        filled(BLOCKS, 257).pack(BLOCKS);
        assertArrayEquals(before, storage.captured);
    }

    @Test void parallelPacksKeepPreviouslyReturnedStreamsStable() throws Exception {
        final int workers = 8;
        final CountDownLatch ready = new CountDownLatch(workers);
        final CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(workers)) {
            final List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < workers; ++i) {
                final PalettedContainer<Value> section = filled(BLOCKS, (i % 2 == 0 ? 5 : 257) + i);
                final long[] expected = section.pack(BLOCKS).storage().orElseThrow().toArray();
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(20, TimeUnit.SECONDS));
                    final PalettedContainer<Value> other = filled(BLOCKS, 31);
                    for (int j = 0; j < 32; ++j) {
                        final var result = section.pack(BLOCKS);
                        final var decoded = PalettedContainer.unpack(BLOCKS, section.pack(BLOCKS), IDS.byId(0), null).getOrThrow();
                        other.pack(BLOCKS);
                        assertArrayEquals(expected, result.storage().orElseThrow().toArray());
                        for (int k = 0; k < BLOCKS.entryCount(); ++k) assertSame(section.get(k), decoded.get(k));
                    }
                    return null;
                }));
            }
            try {
                assertTrue(ready.await(20, TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
            for (final var task : tasks) task.get(30, TimeUnit.SECONDS);
        }
    }

    private static PalettedContainer<Value> filled(final Strategy<Value> strategy, final int count) {
        final PalettedContainer<Value> section = new PalettedContainer<>(IDS.byId(0), strategy, null);
        for (int i = 0; i < strategy.entryCount(); ++i) set(section, strategy, i, IDS.byId(32767 - i % count));
        return section;
    }

    private static void checkWidths(final Strategy<Value> strategy, final int... counts) {
        final Random random = new Random(0x5a17);
        for (final int count : counts) {
            final PalettedContainer<Value> section = new PalettedContainer<>(IDS.byId(0), strategy, null);
            for (int i = 0; i < strategy.entryCount(); ++i) {
                final int id = 32767 - (i < count ? i : random.nextInt(count));
                set(section, strategy, i, IDS.byId(id));
            }
            assertEquals(count, section.pack(strategy).paletteEntries().size());
            assertEncoding(section, strategy, null);
        }
    }

    private static void set(final PalettedContainer<Value> section, final Strategy<Value> strategy, final int index, final Value value) {
        final int side = strategy.entryCount() == 4096 ? 16 : 4;
        section.set(index % side, index / (side * side), index / side % side, value);
    }

    private static void assertEncoding(final PalettedContainer<Value> section, final Strategy<Value> strategy, final Value[] presets) {
        final PackedData<Value> packed = section.pack(strategy);
        final IdentityHashMap<Value, Integer> ids = new IdentityHashMap<>();
        final int[] indices = new int[strategy.entryCount()];
        for (int i = 0; i < indices.length; ++i) {
            final Value value = section.get(i);
            indices[i] = ids.computeIfAbsent(value, key -> ids.size());
            assertSame(value, packed.paletteEntries().get(indices[i]));
        }
        assertEquals(ids.size(), packed.paletteEntries().size());
        final int bits = ids.size() == 1 ? 0 : Math.max(strategy.entryCount() == 4096 ? 4 : 1,
            Integer.SIZE - Integer.numberOfLeadingZeros(ids.size() - 1));
        assertEquals(bits, packed.bitsPerEntry());
        if (bits == 0) {
            assertTrue(packed.storage().isEmpty());
        } else {
            final int perWord = Long.SIZE / bits;
            final long[] expected = new long[(indices.length + perWord - 1) / perWord];
            for (int i = 0; i < indices.length; ++i) {
                expected[i / perWord] |= (long) indices[i] << (bits * (i % perWord));
            }
            assertArrayEquals(expected, packed.storage().orElseThrow().toArray());
        }
        final var decoded = PalettedContainer.unpack(strategy, section.pack(strategy), IDS.byId(0), presets).getOrThrow();
        for (int i = 0; i < indices.length; ++i) assertSame(section.get(i), decoded.get(i));
    }
}
