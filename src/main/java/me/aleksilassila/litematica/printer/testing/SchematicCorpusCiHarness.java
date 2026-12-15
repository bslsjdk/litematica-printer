package me.aleksilassila.litematica.printer.testing;

//#if MC >= 260300
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CI-only parser regression test for a pinned, licensed schematic corpus.
 * Inert unless launched with -Dlitematica.printer.corpusTest=true.
 * It parses every file through Litematica's own loader, then counts actual
 * non-air states from the decoded LitematicaBlockStateContainer data.
 */
public final class SchematicCorpusCiHarness {
    private static final String PROPERTY = "litematica.printer.corpusTest";
    private static final int EXPECTED_FILES = 7;
    private static final long MAX_REGION_VOLUME = 8_000_000L;
    private static final AtomicBoolean REGISTERED = new AtomicBoolean();
    private static boolean completed;

    private SchematicCorpusCiHarness() {
    }

    public static void init() {
        if (!Boolean.getBoolean(PROPERTY) || !REGISTERED.compareAndSet(false, true)) {
            return;
        }

        System.out.println("[SCHEMATIC_CORPUS] HARNESS_ARMED");
        ClientTickEvents.END_CLIENT_TICK.register(SchematicCorpusCiHarness::onClientTick);
    }

    private static void onClientTick(Minecraft client) {
        if (completed) {
            return;
        }

        completed = true;
        run(client);
    }

    private static void run(Minecraft client) {
        Path directory = client.gameDirectory.toPath()
                .resolve("schematics")
                .resolve("corpus");
        List<Path> files;

        try {
            if (!Files.isDirectory(directory)) {
                fail("corpus directory does not exist: " + directory);
                return;
            }

            try (var stream = Files.list(directory)) {
                files = stream
                        .filter(Files::isRegularFile)
                        .filter(SchematicCorpusCiHarness::isSupportedFile)
                        .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                        .toList();
            }
        } catch (IOException exception) {
            fail("could not enumerate corpus directory: " + exception);
            return;
        }

        List<String> reportEntries = new ArrayList<>();
        int passed = 0;
        int failed = 0;

        for (Path file : files) {
            try {
                LitematicaSchematic schematic = SchematicHolder.getInstance().getOrLoad(file);
                if (schematic == null) {
                    throw new IllegalStateException("Litematica returned null");
                }

                Vec3i enclosingSize = schematic.getTotalSize();
                if (enclosingSize == null || enclosingSize.getX() <= 0
                        || enclosingSize.getY() <= 0 || enclosingSize.getZ() <= 0) {
                    throw new IllegalStateException("invalid enclosing size: " + enclosingSize);
                }

                int regions = schematic.getSubRegionCount();
                if (regions <= 0) {
                    throw new IllegalStateException("schematic has no regions");
                }

                long totalVolume = 0;
                long totalNonAir = 0;
                Set<Block> uniqueBlocks = new HashSet<>();
                List<String> regionReports = new ArrayList<>();

                for (String regionName : schematic.getAreaSizes().keySet()) {
                    LitematicaBlockStateContainer container = schematic.getSubRegionContainer(regionName);
                    if (container == null) {
                        throw new IllegalStateException("missing block container for region " + regionName);
                    }

                    Vec3i size = container.getSize();
                    if (size == null || size.getX() <= 0 || size.getY() <= 0 || size.getZ() <= 0) {
                        throw new IllegalStateException("invalid region size for " + regionName + ": " + size);
                    }

                    long volume = (long) size.getX() * (long) size.getY() * (long) size.getZ();
                    if (volume <= 0 || volume > MAX_REGION_VOLUME) {
                        throw new IllegalStateException("region volume outside CI safety bound: " + volume);
                    }
                    totalVolume += volume;

                    long regionNonAir = 0;
                    for (int y = 0; y < size.getY(); y++) {
                        for (int z = 0; z < size.getZ(); z++) {
                            for (int x = 0; x < size.getX(); x++) {
                                BlockState state = container.get(x, y, z);
                                if (!state.isAir()) {
                                    regionNonAir++;
                                    uniqueBlocks.add(state.getBlock());
                                }
                            }
                        }
                    }
                    totalNonAir += regionNonAir;
                    regionReports.add("{"
                            + "\"name\":\"" + json(regionName) + "\","
                            + "\"size\":[" + size.getX() + "," + size.getY() + "," + size.getZ() + "],"
                            + "\"volume\":" + volume + ","
                            + "\"non_air_blocks\":" + regionNonAir
                            + "}");
                }

                if (totalNonAir <= 0 || totalNonAir > totalVolume) {
                    throw new IllegalStateException("invalid decoded non-air block count: " + totalNonAir);
                }

                int metadataBlocks = schematic.getMetadata().getTotalBlocks();
                String title = schematic.getMetadata().getName();
                String record = "{"
                        + "\"file\":\"" + json(file.getFileName().toString()) + "\","
                        + "\"title\":\"" + json(title) + "\","
                        + "\"format\":\"" + json(extension(file)) + "\","
                        + "\"regions\":" + regions + ","
                        + "\"volume\":" + totalVolume + ","
                        + "\"metadata_blocks\":" + metadataBlocks + ","
                        + "\"actual_non_air_blocks\":" + totalNonAir + ","
                        + "\"unique_block_types\":" + uniqueBlocks.size() + ","
                        + "\"data_version\":" + schematic.getMetadata().getMinecraftDataVersion() + ","
                        + "\"region_details\":[" + String.join(",", regionReports) + "]"
                        + "}";
                reportEntries.add(record);
                passed++;
                System.out.println("[SCHEMATIC_CORPUS] PASS file=" + file.getFileName()
                        + " regions=" + regions
                        + " volume=" + totalVolume
                        + " non_air_blocks=" + totalNonAir
                        + " unique_block_types=" + uniqueBlocks.size()
                        + " metadata_blocks=" + metadataBlocks);
            } catch (Throwable throwable) {
                failed++;
                System.out.println("[SCHEMATIC_CORPUS] FAIL file=" + file.getFileName()
                        + " reason=" + throwable);
                reportEntries.add("{\"file\":\"" + json(file.getFileName().toString())
                        + "\",\"error\":\"" + json(throwable.toString()) + "\"}");
            }
        }

        String report = "{\"expected\":" + EXPECTED_FILES
                + ",\"found\":" + files.size()
                + ",\"passed\":" + passed
                + ",\"failed\":" + failed
                + ",\"files\":[" + String.join(",", reportEntries) + "]}";

        try {
            Files.writeString(client.gameDirectory.toPath().resolve("schematic-corpus-report.json"), report);
        } catch (IOException exception) {
            failed++;
            System.out.println("[SCHEMATIC_CORPUS] FAIL could not write report: " + exception);
        }

        if (files.size() == EXPECTED_FILES && passed == EXPECTED_FILES && failed == 0) {
            System.out.println("[SCHEMATIC_CORPUS] PASS total=" + files.size()
                    + " parsed=" + passed + " failed=0");
        } else {
            System.out.println("[SCHEMATIC_CORPUS] FAIL_SUMMARY expected=" + EXPECTED_FILES
                    + " found=" + files.size() + " parsed=" + passed + " failed=" + failed);
        }
    }

    private static boolean isSupportedFile(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        return name.endsWith(".litematic") || name.endsWith(".schem")
                || name.endsWith(".schematic") || name.endsWith(".nbt");
    }

    private static String extension(Path path) {
        String name = path.getFileName().toString();
        int index = name.lastIndexOf('.');
        return index >= 0 ? name.substring(index + 1) : "";
    }

    private static String json(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private static void fail(String reason) {
        System.out.println("[SCHEMATIC_CORPUS] FAIL " + reason);
        System.out.println("[SCHEMATIC_CORPUS] FAIL_SUMMARY expected=" + EXPECTED_FILES
                + " found=0 parsed=0 failed=1");
    }
}
//#else
public final class SchematicCorpusCiHarness {
    public static void init() {
    }
}
//#endif
