/* Copyright (c) YunqiMC. Licensed under GPL-3.0-only. */
import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.ServerBuildInfoImpl;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.chunk.PalettedContainer;

/** Check what this JVM actually loaded, without constructing a server or invoking plugin code. */
public final class RuntimeIdentity {
    private static Path source(final Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
    }

    public static void main(final String[] args) throws Exception {
        final Path server = Path.of(args[0]).toRealPath();
        final Path apiJar = Path.of(args[1]).toRealPath();
        final var loader = RuntimeIdentity.class.getClassLoader();
        SharedConstants.tryDetectVersion();
        final var info = ServerBuildInfo.buildInfo();
        if (info.getClass() != ServerBuildInfoImpl.class || !source(info.getClass()).equals(server)
                || !source(PalettedContainer.class).equals(server) || !source(ServerBuildInfo.class).equals(apiJar)
                || !info.isBrandCompatible(ServerBuildInfo.BRAND_PAPER_ID)) {
            throw new AssertionError("unexpected server class source or missing Paper compatibility");
        }
        final String release;
        if (args[2].equals("yunqi")) {
            final var version = Class.forName("dev.yunqimc.server.YunqiVersion", false, loader);
            final var api = Class.forName("dev.yunqimc.api.YunqiServer", false, loader);
            final var craft = Class.forName("org.bukkit.craftbukkit.CraftServer", false, loader);
            if (!source(version).equals(server) || !source(craft).equals(server)
                    || !source(api).equals(apiJar) || !api.isAssignableFrom(craft)) {
                throw new AssertionError("missing YunqiMC API implementation");
            }
            release = (String) version.getField("VERSION").get(null);
        } else {
            release = "-";
        }
        try (var data = Objects.requireNonNull(PalettedContainer.class.getResourceAsStream("PalettedContainer.class"))) {
            final byte[] hash = MessageDigest.getInstance("SHA-256").digest(data.readAllBytes());
            System.out.println(String.join(",", info.brandId().asString(), info.brandName(), info.minecraftVersionId(),
                info.gitCommit().orElseThrow(), release, HexFormat.of().formatHex(hash)));
        }
    }
}
