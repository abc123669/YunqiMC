/* Copyright (c) YunqiMC. Licensed under GPL-3.0-only. */
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.shorts.ShortList;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

/** Isolated Minecraft 1.21.11 data-pack, archive and packet compatibility check. No server or sockets. */
@SuppressWarnings("deprecation") // Common 1.21.11 overloads; no ServerLevel or anti-xray packet context.
public final class ChunkArchiveProbe {
    private static final int MIN_SECTION = -4;
    private static final int HEIGHT = 24;
    private static final int[] CARDINALITIES = {
        1, 2, 3, 15, 16, 17, 31, 32, 33, 63, 64, 65,
        127, 128, 129, 255, 256, 257, 511, 512, 513, 1024, 2048, 4096
    };
    private static final int[] BIOME_COUNTS = {1, 2, 3, 4, 5, 7, 8, 9, 15, 16, 17, 64};
    private static final Path DIRECTORY = Path.of("fixture");
    private static final Path REGION = DIRECTORY.resolve("r.-1.0.mca");
    private static final Path MARKER = DIRECTORY.resolve("generated.sha256");

    private final RegistryAccess access;
    private final Registry<Biome> biomes;
    private final PalettedContainerFactory factory;
    private final List<ChunkPos> positions = List.of(
        new ChunkPos(-32, 0), new ChunkPos(-31, 1), new ChunkPos(-16, 16), new ChunkPos(-1, 31));
    private final List<Block> terrain = List.of(
        Blocks.BEDROCK, Blocks.DEEPSLATE, Blocks.STONE, Blocks.DIRT, Blocks.GRASS_BLOCK,
        Blocks.WATER, Blocks.SAND, Blocks.OAK_LOG, Blocks.OAK_LEAVES, Blocks.AIR);

    private ChunkArchiveProbe(final RegistryAccess access) {
        this.access = access;
        this.biomes = access.lookupOrThrow(Registries.BIOME);
        this.factory = PalettedContainerFactory.create(access);
        check(Block.BLOCK_STATE_REGISTRY.size() == 29671 && this.biomes.size() == 65, "unexpected registries");
    }

    private static void check(final boolean condition, final String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static BlockState state(final int id) {
        return Objects.requireNonNull(Block.BLOCK_STATE_REGISTRY.byId(id));
    }

    private BlockState expectedBlock(final int chunk, final int section, final int index) {
        return switch (chunk) {
            case 0 -> state((section * 4096 + index) % 29671); // traverse every registered state
            case 1 -> state((index * 109) % CARDINALITIES[section]);
            case 2 -> switch (section % 4) { // collapse an expanded palette
                case 0 -> Blocks.AIR.defaultBlockState();
                case 1 -> (index == 4095 ? Blocks.STONE : Blocks.AIR).defaultBlockState();
                case 2 -> (index % 5 == 0 ? Blocks.WATER : Blocks.LAVA).defaultBlockState();
                default -> (index % 7 == 0 ? Blocks.REPEATER : Blocks.REDSTONE_WIRE).defaultBlockState();
            };
            case 3 -> terrain.get(Math.min(9, (section * 16 + (index >> 8) + index % 3) / 18)).defaultBlockState();
            default -> throw new IllegalArgumentException();
        };
    }

    private Holder<Biome> expectedBiome(final int chunk, final int section, final int index) {
        final int count = BIOME_COUNTS[section % BIOME_COUNTS.length];
        return this.biomes.get((section * 11 + chunk * 17 + index % count) % 65).orElseThrow();
    }

    private LevelChunkSection section(final int chunk, final int y) {
        final var habitats = this.factory.createForBiomes();
        for (int i = 0; i < 64; ++i) habitats.set(i & 3, i >> 4, i >> 2 & 3, expectedBiome(chunk, y, i));
        final var section = new LevelChunkSection(this.factory.createForBlockStates(), habitats);
        if (chunk == 2) {
            for (int i = 0; i < 257; ++i) section.setBlockState(i & 15, i >> 8, i >> 4 & 15, state(i));
        }
        for (int i = 0; i < 4096; ++i) {
            final BlockState previous = section.setBlockState(
                i & 15, i >> 8, i >> 4 & 15, expectedBlock(chunk, y, i), (i & 1) == 0);
            check(previous == (chunk == 2 && i < 257 ? state(i) : this.factory.defaultBlockState()), "previous state");
        }
        verifySection(section, chunk, y);
        return section;
    }

    private void verifySection(final LevelChunkSection section, final int chunk, final int y) {
        boolean empty = true;
        for (int i = 0; i < 4096; ++i) {
            final BlockState expected = expectedBlock(chunk, y, i);
            empty &= expected.isAir();
            if (section.getBlockState(i & 15, i >> 8, i >> 4 & 15) != expected) {
                throw new AssertionError("block: " + chunk + "/" + y + "/" + i);
            }
        }
        check(section.hasOnlyAir() == empty, "nonempty counter");
        verifyBiomes(section, chunk, y);
    }

    private void verifyBiomes(final LevelChunkSection section, final int chunk, final int y) {
        for (int i = 0; i < 64; ++i) {
            if (section.getNoiseBiome(i & 3, i >> 4, i >> 2 & 3) != expectedBiome(chunk, y, i)) {
                throw new AssertionError("biome: " + chunk + "/" + y + "/" + i);
            }
        }
    }

    private CompoundTag archive(final ChunkPos pos, final List<LevelChunkSection> sections) {
        final var entries = new ArrayList<SerializableChunkData.SectionData>();
        for (int y = 0; y < HEIGHT; ++y) {
            entries.add(new SerializableChunkData.SectionData(MIN_SECTION + y, sections.get(y), null, null));
        }
        return new SerializableChunkData(this.factory, pos, MIN_SECTION, 42, 1, ChunkStatus.FULL, null, null,
            UpgradeData.EMPTY, null, Map.of(), new ChunkAccess.PackedTicks(List.of(), List.of()),
            new ShortList[HEIGHT], false, entries, List.of(), List.of(), new CompoundTag(), null).write();
    }

    private void verifyArchive(final CompoundTag tag, final int chunk) {
        // Paper's top-level parse requires a live ServerLevel. Use its exact section codecs instead.
        final var sections = tag.getListOrEmpty("sections");
        check(sections.size() == HEIGHT, "section count");
        for (int y = 0; y < HEIGHT; ++y) {
            final var entry = sections.getCompound(y).orElseThrow();
            check(entry.getByte("Y").orElseThrow() == MIN_SECTION + y, "section Y");
            final var blocks = this.factory.blockStatesContainerCodec()
                .parse(NbtOps.INSTANCE, entry.getCompound("block_states").orElseThrow()).getOrThrow();
            final var habitats = this.factory.biomeContainerRWCodec()
                .parse(NbtOps.INSTANCE, entry.getCompound("biomes").orElseThrow()).getOrThrow();
            verifySection(new LevelChunkSection(blocks, habitats), chunk, y);
        }
    }

    private byte[] chunkPacket(final ChunkPos pos, final List<LevelChunkSection> sections) {
        final var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), this.access);
        try {
            buffer.writeInt(pos.x).writeInt(pos.z);
            buffer.writeVarInt(0); // no heightmaps
            buffer.writeVarInt(sections.stream().mapToInt(LevelChunkSection::getSerializedSize).sum());
            for (final var section : sections) section.write(buffer);
            buffer.writeVarInt(0); // no block entities
            for (int i = 0; i < 6; ++i) buffer.writeVarInt(0); // four empty light masks and two empty lists
            return ByteBufUtil.getBytes(buffer);
        } finally {
            buffer.release();
        }
    }

    private void verifyChunkPacket(final byte[] packet, final int chunk) {
        final var input = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(packet), this.access);
        final var output = new RegistryFriendlyByteBuf(Unpooled.buffer(), this.access);
        try {
            final var codec = ClientboundLevelChunkWithLightPacket.STREAM_CODEC;
            final var value = codec.decode(input);
            final var pos = this.positions.get(chunk);
            check(!input.isReadable() && value.getX() == pos.x && value.getZ() == pos.z, "chunk envelope");
            codec.encode(output, value);
            check(Arrays.equals(packet, ByteBufUtil.getBytes(output)), "chunk re-encode");
            final var data = value.getChunkData().getReadBuffer();
            try {
                for (int y = 0; y < HEIGHT; ++y) {
                    final var section = new LevelChunkSection(this.factory);
                    section.read(data);
                    verifySection(section, chunk, y);
                }
                check(!data.isReadable(), "trailing chunk bytes");
            } finally {
                data.release();
            }
        } finally {
            output.release();
            input.release();
        }
    }

    private static byte[] biomePacket(final ChunkPos pos, final List<LevelChunkSection> sections) {
        final var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (final var section : sections) section.getBiomes().write(buffer);
            final var entry = new ClientboundChunksBiomesPacket.ChunkBiomeData(pos, ByteBufUtil.getBytes(buffer));
            buffer.clear();
            ClientboundChunksBiomesPacket.STREAM_CODEC.encode(buffer, new ClientboundChunksBiomesPacket(List.of(entry)));
            return ByteBufUtil.getBytes(buffer);
        } finally {
            buffer.release();
        }
    }

    private void verifyBiomePacket(final byte[] packet, final int chunk) {
        final var input = new FriendlyByteBuf(Unpooled.wrappedBuffer(packet));
        try {
            final var entries = ClientboundChunksBiomesPacket.STREAM_CODEC.decode(input).chunkBiomeData();
            check(!input.isReadable() && entries.size() == 1, "biome envelope");
            final var entry = entries.getFirst();
            check(this.positions.get(chunk).equals(entry.pos()), "biome coordinates");
            final var data = entry.getReadBuffer();
            try {
                final var section = new LevelChunkSection(this.factory);
                final BlockState marker = Blocks.STONE.defaultBlockState();
                section.setBlockState(15, 15, 15, marker);
                for (int y = 0; y < HEIGHT; ++y) {
                    section.readBiomes(data);
                    verifyBiomes(section, chunk, y);
                    check(section.getBlockState(15, 15, 15) == marker, "biome update modified blocks");
                }
                check(!data.isReadable(), "trailing biome bytes");
            } finally {
                data.release();
            }
        } finally {
            input.release();
        }
    }

    private static byte[] exchange(final Path name, final byte[] expected, final boolean write) throws IOException {
        if (write) Files.write(name, expected, StandardOpenOption.CREATE_NEW);
        check(Files.isRegularFile(name, LinkOption.NOFOLLOW_LINKS) && Files.size(name) == expected.length,
            "unexpected packet file: " + name);
        final byte[] actual = Files.readAllBytes(name);
        check(Arrays.equals(actual, expected), "packet mismatch: " + name);
        return actual;
    }

    private static String regionDigest() throws Exception {
        check(Files.isRegularFile(REGION, LinkOption.NOFOLLOW_LINKS) && Files.size(REGION) <= 2 * 1024 * 1024,
            "expected a generated test region");
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(REGION)));
    }

    private void run(final boolean write) throws Exception {
        if (write) {
            Files.createDirectory(DIRECTORY);
        } else {
            // RegionFile opens read-write. Only open a fresh copy of this probe's own generated input.
            check(Files.isDirectory(DIRECTORY, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(MARKER, LinkOption.NOFOLLOW_LINKS)
                && Files.size(MARKER) == 64 && Files.readString(MARKER).equals(regionDigest()),
                "missing or changed generated region");
        }
        final var info = new RegionStorageInfo("fixture", Level.OVERWORLD, "chunk");
        final var packets = MessageDigest.getInstance("SHA-256");
        int packetBytes = 0;
        try (final var region = new RegionFile(info, REGION, DIRECTORY, RegionFileVersion.VERSION_DEFLATE, false)) {
            for (int chunk = 0; chunk < this.positions.size(); ++chunk) {
                final var pos = this.positions.get(chunk);
                final var sections = new ArrayList<LevelChunkSection>();
                for (int y = 0; y < HEIGHT; ++y) sections.add(section(chunk, y));
                final var tag = archive(pos, sections);
                if (write) {
                    try (final var output = region.getChunkDataOutputStream(pos)) {
                        NbtIo.write(tag, output);
                    }
                } else {
                    check(region.doesChunkExist(pos), "missing region entry");
                    try (final var input = Objects.requireNonNull(region.getChunkDataInputStream(pos))) {
                        final var actual = NbtIo.read(input);
                        check(input.read() == -1 && tag.equals(actual), "archive mismatch: " + pos);
                        verifyArchive(actual, chunk);
                    }
                }
                final byte[] blocks = exchange(DIRECTORY.resolve(chunk + ".chunk"), chunkPacket(pos, sections), write);
                final byte[] biomes = exchange(DIRECTORY.resolve(chunk + ".biomes"), biomePacket(pos, sections), write);
                verifyChunkPacket(blocks, chunk);
                verifyBiomePacket(biomes, chunk);
                packets.update(blocks);
                packets.update(biomes);
                packetBytes += blocks.length + biomes.length;
            }
        }
        if (write) Files.writeString(MARKER, regionDigest(), StandardOpenOption.CREATE_NEW);
        else check(Files.readString(MARKER).equals(regionDigest()), "input region changed during verification");
        final int chunks = this.positions.size();
        Files.writeString(Path.of("receipt.txt"), (write ? "write" : "read") + "," + chunks + ","
            + (chunks * HEIGHT) + "," + packetBytes + ","
            + HexFormat.of().formatHex(packets.digest()) + "\n", StandardOpenOption.CREATE_NEW);
    }

    public static void main(final String[] args) throws Exception {
        check(args.length == 1 && (args[0].equals("write") || args[0].equals("read")), "use write or read");
        final var error = System.err;
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        System.setErr(error); // Keep assertion failures visible even if the logging queue is shutting down.
        final var builtins = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        try (final var resources = new MultiPackResourceManager(PackType.SERVER_DATA,
                List.of(ServerPacksSource.createVanillaPackSource()))) {
            final var tags = TagLoader.loadTagsForExistingRegistries(resources, builtins);
            final var lookups = TagLoader.buildUpdatedLookups(builtins, tags);
            final var worldgen = RegistryDataLoader.load(resources, lookups, RegistryDataLoader.WORLDGEN_REGISTRIES);
            new ChunkArchiveProbe(worldgen).run(args[0].equals("write"));
        }
    }
}
