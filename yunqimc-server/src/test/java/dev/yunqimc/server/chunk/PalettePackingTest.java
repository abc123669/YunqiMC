/* Copyright (c) YunqiMC. Licensed under GPL-3.0-only. */
package dev.yunqimc.server.chunk;

import static org.junit.jupiter.api.Assertions.*;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.LongStream;
import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO.PackedData;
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
        final int side = strategy == BLOCKS ? 16 : 4;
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
        final int bits = ids.size() == 1 ? 0 : Math.max(strategy == BLOCKS ? 4 : 1,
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
