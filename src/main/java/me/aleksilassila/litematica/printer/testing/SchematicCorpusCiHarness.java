package me.aleksilassila.litematica.printer.testing;

//#if MC >= 260300
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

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
 * CI-only parser regression test for modern Litematica files.
 * Inert unless launched with -Dlitematica.printer.corpusTest=true.
 * Loads each file through Litematica's real loader and counts decoded block states.
 */
public final class SchematicCorpusCiHarness {
    private static final String PROPERTY = "litematica.printer.corpusTest";
    private static final int EXPECTED_FILES = 18;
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
        if (completed) return;
        completed = true;
        run(client);
    }

    private static void run(Minecraft client) {
        // Litematica resolves palette block identifiers through this registry access.
        // In a title-screen-only CI client no world has installed it yet, so seed
        // the access from Minecraft's bootstrapped static registries.
        SchematicWorldHandler.INSTANCE.setDynamicRegistryManager(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));

        Path directory = client.gameDirectory.toPath()
                .resolve("schematics")
                .resolve("ci-corpus");
        List<Path> files;

        try {
            if (!Files.isDirectory(directory)) {
                fail("modern Litematica corpus directory does not exist: " + directory);
                return;
            }
            try (var stream = Files.list(directory)) {
                files = stream
                        .filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().toLowerCase().endsWith(".litematic"))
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
        long corpusWaterSources = 0;
        long corpusFlowingWater = 0;
        long corpusWaterlogged = 0;
        long corpusLavaSources = 0;
        long corpusFlowingLava = 0;
        boolean userFluidFixturePassed = false;
        String userFluidFixtureRecord = "null";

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
                long waterSources = 0;
                long flowingWater = 0;
                long waterlogged = 0;
                long lavaSources = 0;
                long flowingLava = 0;
                long observers = 0;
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
                    long regionWaterSources = 0;
                    long regionFlowingWater = 0;
                    long regionWaterlogged = 0;
                    long regionLavaSources = 0;
                    long regionFlowingLava = 0;

                    for (int y = 0; y < size.getY(); y++) {
                        for (int z = 0; z < size.getZ(); z++) {
                            for (int x = 0; x < size.getX(); x++) {
                                BlockState state = container.get(x, y, z);
                                if (!state.isAir()) {
                                    regionNonAir++;
                                    uniqueBlocks.add(state.getBlock());
                                }

                                if (state.is(Blocks.WATER)) {
                                    int level = state.getValue(LiquidBlock.LEVEL);
                                    if (level == 0) regionWaterSources++;
                                    else regionFlowingWater++;
                                } else if (state.is(Blocks.LAVA)) {
                                    int level = state.getValue(LiquidBlock.LEVEL);
                                    if (level == 0) regionLavaSources++;
                                    else regionFlowingLava++;
                                }

                                if (state.hasProperty(BlockStateProperties.WATERLOGGED)
                                        && state.getValue(BlockStateProperties.WATERLOGGED)) {
                                    regionWaterlogged++;
                                }
                            }
                        }
                    }

                    totalNonAir += regionNonAir;
                    waterSources += regionWaterSources;
                    flowingWater += regionFlowingWater;
                    waterlogged += regionWaterlogged;
                    lavaSources += regionLavaSources;
                    flowingLava += regionFlowingLava;
                    regionReports.add("{"
                            + "\"name\":\"" + json(regionName) + "\","
                            + "\"size\":[" + size.getX() + "," + size.getY() + "," + size.getZ() + "],"
                            + "\"volume\":" + volume + ","
                            + "\"non_air_blocks\":" + regionNonAir + ","
                            + "\"water_source\":" + regionWaterSources + ","
                            + "\"water_flowing\":" + regionFlowingWater + ","
                            + "\"waterlogged_blocks\":" + regionWaterlogged + ","
                            + "\"lava_source\":" + regionLavaSources + ","
                            + "\"lava_flowing\":" + regionFlowingLava
                            + "}");
                }

                if (totalNonAir <= 0 || totalNonAir > totalVolume) {
                    throw new IllegalStateException("invalid decoded non-air block count: " + totalNonAir);
                }

                int metadataBlocks = schematic.getMetadata().getTotalBlocks();
                String title = String.valueOf(schematic.getMetadata().getName());
                String record = "{"
                        + "\"file\":\"" + json(file.getFileName().toString()) + "\","
                        + "\"title\":\"" + json(title) + "\","
                        + "\"format\":\"litematic\","
                        + "\"regions\":" + regions + ","
                        + "\"volume\":" + totalVolume + ","
                        + "\"metadata_blocks\":" + metadataBlocks + ","
                        + "\"actual_non_air_blocks\":" + totalNonAir + ","
                        + "\"unique_block_types\":" + uniqueBlocks.size() + ","
                        + "\"water_source\":" + waterSources + ","
                        + "\"water_flowing\":" + flowingWater + ","
                        + "\"waterlogged_blocks\":" + waterlogged + ","
                        + "\"lava_source\":" + lavaSources + ","
                        + "\"lava_flowing\":" + flowingLava + ","
                        + "\"data_version\":" + schematic.getMetadata().getMinecraftDataVersion() + ","
                        + "\"region_details\":[" + String.join(",", regionReports) + "]"
                        + "}";
                reportEntries.add(record);
                passed++;
                corpusWaterSources += waterSources;
                corpusFlowingWater += flowingWater;
                corpusWaterlogged += waterlogged;
                corpusLavaSources += lavaSources;
                corpusFlowingLava += flowingLava;

                System.out.println("[SCHEMATIC_CORPUS] PASS file=" + file.getFileName()
                        + " regions=" + regions
                        + " volume=" + totalVolume
                        + " non_air_blocks=" + totalNonAir
                        + " unique_block_types=" + uniqueBlocks.size()
                        + " water_source=" + waterSources
                        + " water_flowing=" + flowingWater
                        + " waterlogged_blocks=" + waterlogged
                        + " lava_source=" + lavaSources
                        + " lava_flowing=" + flowingLava
                        + " metadata_blocks=" + metadataBlocks);
            } catch (Throwable throwable) {
                failed++;
                System.out.println("[SCHEMATIC_CORPUS] FAIL file=" + file.getFileName()
                        + " reason=" + throwable);
                reportEntries.add("{\"file\":\"" + json(file.getFileName().toString())
                        + "\",\"error\":\"" + json(throwable.toString()) + "\"}");
            }
        }

        try {
            userFluidFixtureRecord = verifyUserFluidFixture(client);
            userFluidFixturePassed = true;
        } catch (Throwable throwable) {
            failed++;
            System.out.println("[SCHEMATIC_CORPUS] FLUID_FIXTURE_FAIL reason=" + throwable);
            userFluidFixtureRecord = "{\"error\":\"" + json(throwable.toString()) + "\"}";
        }

        String report = "{"
                + "\"expected\":" + EXPECTED_FILES + ","
                + "\"found\":" + files.size() + ","
                + "\"passed\":" + passed + ","
                + "\"failed\":" + failed + ","
                + "\"fluid_totals\":{"
                + "\"water_source\":" + corpusWaterSources + ","
                + "\"water_flowing\":" + corpusFlowingWater + ","
                + "\"waterlogged_blocks\":" + corpusWaterlogged + ","
                + "\"lava_source\":" + corpusLavaSources + ","
                + "\"lava_flowing\":" + corpusFlowingLava
                + "},"
                + "\"user_fluid_fixture\":" + userFluidFixtureRecord + ","
                + "\"files\":[" + String.join(",", reportEntries) + "]"
                + "}";

        try {
            Files.writeString(client.gameDirectory.toPath().resolve("schematic-corpus-report.json"), report);
        } catch (IOException exception) {
            failed++;
            System.out.println("[SCHEMATIC_CORPUS] FAIL could not write report: " + exception);
        }

        if (files.size() == EXPECTED_FILES && passed == EXPECTED_FILES
                && failed == 0 && userFluidFixturePassed) {
            System.out.println("[SCHEMATIC_CORPUS] PASS total=" + files.size()
                    + " parsed=" + passed + " failed=0"
                    + " user_fluid_fixture=passed"
                    + " water_source=" + corpusWaterSources
                    + " water_flowing=" + corpusFlowingWater
                    + " waterlogged_blocks=" + corpusWaterlogged
                    + " lava_source=" + corpusLavaSources
                    + " lava_flowing=" + corpusFlowingLava);
        } else {
            System.out.println("[SCHEMATIC_CORPUS] FAIL_SUMMARY expected=" + EXPECTED_FILES
                    + " found=" + files.size() + " parsed=" + passed + " failed=" + failed);
        }
    }

    private static String verifyUserFluidFixture(Minecraft client) throws IOException {
        Path file = client.gameDirectory.toPath()
                .resolve("schematics")
                .resolve("ci-fluid-fixtures")
                .resolve("brush-machine.litematic");
        if (!Files.isRegularFile(file)) {
            throw new IOException("user fluid fixture is missing: " + file);
        }

        LitematicaSchematic schematic = SchematicHolder.getInstance().getOrLoad(file);
        if (schematic == null) {
            throw new IllegalStateException("Litematica rejected user fluid fixture: " + file.getFileName());
        }

        try {
            long volume = 0;
            long nonAir = 0;
            long waterSource = 0;
            long waterFlowing = 0;
            long waterlogged = 0;
            long lavaSource = 0;
            long lavaFlowing = 0;
            long observers = 0;
            Vec3i onlyRegionSize = null;

            for (String regionName : schematic.getAreaSizes().keySet()) {
                LitematicaBlockStateContainer container = schematic.getSubRegionContainer(regionName);
                if (container == null) {
                    throw new IllegalStateException("missing fixture block container: " + regionName);
                }
                Vec3i size = container.getSize();
                if (size == null) {
                    throw new IllegalStateException("fixture region has no size: " + regionName);
                }
                onlyRegionSize = size;
                volume += (long) size.getX() * size.getY() * size.getZ();

                for (int y = 0; y < size.getY(); y++) {
                    for (int z = 0; z < size.getZ(); z++) {
                        for (int x = 0; x < size.getX(); x++) {
                            BlockState state = container.get(x, y, z);
                            if (!state.isAir()) nonAir++;
                            if (state.is(Blocks.WATER)) {
                                if (state.getValue(LiquidBlock.LEVEL) == 0) waterSource++;
                                else waterFlowing++;
                            } else if (state.is(Blocks.LAVA)) {
                                if (state.getValue(LiquidBlock.LEVEL) == 0) lavaSource++;
                                else lavaFlowing++;
                            }
                            if (state.hasProperty(BlockStateProperties.WATERLOGGED)
                                    && state.getValue(BlockStateProperties.WATERLOGGED)) {
                                waterlogged++;
                            }
                            if (state.is(Blocks.OBSERVER)) observers++;
                        }
                    }
                }
            }

            if (schematic.getSubRegionCount() != 1
                    || onlyRegionSize == null
                    || onlyRegionSize.getX() != 7
                    || onlyRegionSize.getY() != 8
                    || onlyRegionSize.getZ() != 7
                    || volume != 392
                    || nonAir != 104
                    || waterSource != 1
                    || waterFlowing != 2
                    || waterlogged != 20
                    || lavaSource != 1
                    || lavaFlowing != 8
                    || observers != 6) {
                throw new IllegalStateException("fixture counts differ from the pinned regression: "
                        + "regions=" + schematic.getSubRegionCount()
                        + " size=" + onlyRegionSize
                        + " volume=" + volume
                        + " non_air=" + nonAir
                        + " water_source=" + waterSource
                        + " water_flowing=" + waterFlowing
                        + " waterlogged=" + waterlogged
                        + " lava_source=" + lavaSource
                        + " lava_flowing=" + lavaFlowing
                        + " observers=" + observers);
            }

            System.out.println("[SCHEMATIC_CORPUS] FLUID_FIXTURE_PASS file=" + file.getFileName()
                    + " size=7x8x7 non_air=104"
                    + " water_source=1 water_flowing=2 waterlogged=20"
                    + " lava_source=1 lava_flowing=8 observers=6");

            return "{"
                    + "\"file\":\"" + json(file.getFileName().toString()) + "\","
                    + "\"format\":\"litematic\","
                    + "\"size\":[7,8,7],"
                    + "\"volume\":392,"
                    + "\"non_air_blocks\":104,"
                    + "\"water_source\":1,"
                    + "\"water_flowing\":2,"
                    + "\"waterlogged_blocks\":20,"
                    + "\"lava_source\":1,"
                    + "\"lava_flowing\":8,"
                    + "\"observers\":6"
                    + "}";
        } finally {
            SchematicHolder.getInstance().removeSchematic(schematic);
        }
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
//$$ public final class SchematicCorpusCiHarness {
//$$     public static void init() {
//$$     }
//$$ }
//#endif
