package me.aleksilassila.litematica.printer.testing;

//#if MC >= 260300
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.util.FileType;
import fi.dy.masa.malilib.util.data.tag.CompoundData;
import fi.dy.masa.malilib.util.data.tag.ListData;
import fi.dy.masa.malilib.util.data.tag.LongArrayData;
import fi.dy.masa.malilib.util.data.tag.util.DataTypeUtils;
import me.aleksilassila.litematica.printer.config.Configs;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
//#endif

/**
 * CI-only driver for a real Fabric client. It is inert unless the JVM is
 * launched with -Dlitematica.printer.ciTest=true.
 *
 * The test creates a tiny in-memory Litematica schematic containing one
 * upward-facing Observer, loads a real placement, enables the real Printer
 * module, and reports the server-acknowledged block state.
 */
public final class PrinterCiTestHarness {
    private static final String PROPERTY = "litematica.printer.ciTest";

    //#if MC >= 260300
    private static final BlockPos PLACEMENT_ORIGIN = new BlockPos(0, 64, 0);
    private static final BlockPos TARGET = new BlockPos(0, 65, 0);
    private static final BlockPos READY_MARKER = new BlockPos(4, 64, 0);
    private static final int MAX_TICKS = 1800;
    private static final int EXPECTED_CORPUS_FILES = 18;

    private static final AtomicBoolean REGISTERED = new AtomicBoolean();
    private static List<Path> corpusFiles = List.of();
    private static int corpusIndex;
    private static boolean corpusScanStarted;
    private static boolean placementCreated;
    private static boolean terminal;
    private static int ticks;
    //#endif

    private PrinterCiTestHarness() {
    }

    public static void init() {
        //#if MC >= 260300
        if (!Boolean.getBoolean(PROPERTY) || !REGISTERED.compareAndSet(false, true)) {
            return;
        }
        System.out.println("[PRINTER_CI_TEST] HARNESS_ARMED");
        ClientTickEvents.END_CLIENT_TICK.register(PrinterCiTestHarness::onClientTick);
        //#endif
    }

    //#if MC >= 260300
    private static void onClientTick(Minecraft client) {
        if (terminal || client.player == null || client.level == null) {
            return;
        }

        if (!client.level.getBlockState(READY_MARKER).is(Blocks.GOLD_BLOCK)) {
            return;
        }
        ticks++;
        if (!corpusScanStarted) {
            if (!discoverCorpus(client)) {
                return;
            }
        }
        if (corpusIndex < corpusFiles.size()) {
            loadNextCorpusSchematic();
            return;
        }
        if (!placementCreated) {
            try {
                LitematicaSchematic schematic = createObserverSchematic();
                if (schematic.getSubRegionCount() != 1) {
                    fail("schematic region count was " + schematic.getSubRegionCount());
                    return;
                }

                SchematicHolder.getInstance().addSchematic(schematic, false);
                SchematicPlacement placement = SchematicPlacement.createFor(
                        schematic, PLACEMENT_ORIGIN, "Printer CI Observer", true, true);
                DataManager.getSchematicPlacementManager().addSchematicPlacement(placement, false);

                Configs.Print.SAFELY_OBSERVER.setBooleanValue(true);
                Configs.Print.ENABLED.setBooleanValue(true);
                Configs.Print.PRINT_ICE_FOR_WATER.setBooleanValue(false);
                Configs.Print.PLACE_IN_AIR.setBooleanValue(false);
                Configs.Placement.PRINT_USE_PACKET.setBooleanValue(false);
                Configs.Placement.PLACE_INTERVAL.setIntegerValue(1);
                Configs.Placement.PLACE_BLOCKS_PER_TICK.setIntegerValue(1);
                Configs.Core.LAG_CHECK.setBooleanValue(false);
                Configs.Core.WORK_SWITCH.setBooleanValue(true);

                placementCreated = true;
                System.out.println("[PRINTER_CI_TEST] PLACEMENT_READY target=" + TARGET
                        + " requiredFacing=UP");
            } catch (Throwable throwable) {
                fail("could not create/load the schematic placement: " + throwable);
                throwable.printStackTrace();
                return;
            }
        }

        BlockState actual = client.level.getBlockState(TARGET);
        if (actual.is(Blocks.OBSERVER)) {
            Direction actualFacing = actual.getValue(ObserverBlock.FACING);
            if (actualFacing == Direction.UP) {
                terminal = true;
                Configs.Core.WORK_SWITCH.setBooleanValue(false);
                System.out.println("[PRINTER_CI_TEST] PASS_OBSERVER facing=up target=" + TARGET);
            } else {
                fail("observer placed with facing=" + actualFacing + ", expected=UP");
            }
            return;
        }

        if (ticks >= MAX_TICKS) {
            fail("timed out waiting for server-confirmed Observer; actual=" + actual);
        }
    }

    private static boolean discoverCorpus(Minecraft client) {
        Path directory = client.gameDirectory.toPath().resolve("schematics").resolve("ci-corpus");
        try {
            if (!Files.isDirectory(directory)) {
                fail("schematic corpus directory does not exist: " + directory);
                return false;
            }
            try (Stream<Path> files = Files.list(directory)) {
                corpusFiles = files
                        .filter(Files::isRegularFile)
                        .filter(file -> file.getFileName().toString().endsWith(".litematic"))
                        .sorted(Comparator.comparing(file -> file.getFileName().toString()))
                        .toList();
            }
            if (corpusFiles.size() != EXPECTED_CORPUS_FILES) {
                fail("expected " + EXPECTED_CORPUS_FILES + " corpus files, found " + corpusFiles.size());
                return false;
            }
            corpusScanStarted = true;
            System.out.println("[PRINTER_CI_TEST] CORPUS_BEGIN count=" + corpusFiles.size()
                    + " directory=" + directory);
            return true;
        } catch (IOException exception) {
            fail("could not enumerate schematic corpus: " + exception);
            exception.printStackTrace();
            return false;
        }
    }

    private static void loadNextCorpusSchematic() {
        Path file = corpusFiles.get(corpusIndex);
        long startNanos = System.nanoTime();
        LitematicaSchematic schematic = null;
        try {
            schematic = SchematicHolder.getInstance().getOrLoad(file);
            if (schematic == null) {
                fail("Litematica rejected corpus file: " + file.getFileName());
                return;
            }
            int regions = schematic.getSubRegionCount();
            int blocks = schematic.getMetadata().getTotalBlocks();
            if (regions <= 0 || blocks <= 0) {
                fail("invalid loaded schematic metadata for " + file.getFileName()
                        + ": regions=" + regions + ", blocks=" + blocks);
                return;
            }
            var size = schematic.getTotalSize();
            long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
            System.out.println("[PRINTER_CI_TEST] CORPUS_LOADED id=" + file.getFileName()
                    + " blocks=" + blocks + " regions=" + regions
                    + " size=" + size.getX() + "x" + size.getY() + "x" + size.getZ()
                    + " elapsedMs=" + elapsedMillis);
            corpusIndex++;
            if (corpusIndex == corpusFiles.size()) {
                System.out.println("[PRINTER_CI_TEST] CORPUS_PASS count=" + corpusIndex);
            }
        } catch (Throwable throwable) {
            fail("Litematica failed to load " + file.getFileName() + ": " + throwable);
            throwable.printStackTrace();
        } finally {
            if (schematic != null) {
                SchematicHolder.getInstance().removeSchematic(schematic);
            }
        }
    }

    private static LitematicaSchematic createObserverSchematic() {
        LitematicaBlockStateContainer container = new LitematicaBlockStateContainer(1, 3, 1);
        BlockState observer = Blocks.OBSERVER.defaultBlockState()
                .setValue(ObserverBlock.FACING, Direction.UP);
        container.set(0, 1, 0, observer);
        container.set(0, 2, 0, Blocks.STONE.defaultBlockState());

        long now = System.currentTimeMillis();
        CompoundData metadata = new CompoundData();
        metadata.putString("Name", "Printer CI Observer");
        metadata.putString("Author", "Printer CI");
        metadata.putString("Description", "Automated 26.3 Observer placement regression test");
        metadata.putInt("RegionCount", 1);
        metadata.putInt("TotalVolume", 3);
        metadata.putInt("TotalBlocks", 2);
        metadata.putLong("TimeCreated", now);
        metadata.putLong("TimeModified", now);
        metadata.put("EnclosingSize", DataTypeUtils.createVec3iTag(new BlockPos(1, 3, 1)));

        CompoundData region = new CompoundData();
        region.put("BlockStatePalette", container.getPalette().writeToData());
        region.put("BlockStates", new LongArrayData(container.getBackingLongArray()));
        region.put("TileEntities", new ListData());
        region.put("Entities", new ListData());
        region.put("PendingBlockTicks", new ListData());
        region.put("PendingFluidTicks", new ListData());
        region.put("Position", DataTypeUtils.createBlockPosTag(BlockPos.ZERO));
        region.put("Size", DataTypeUtils.createBlockPosTag(new BlockPos(1, 3, 1)));

        CompoundData regions = new CompoundData();
        regions.put("PrinterCI", region);

        CompoundData root = new CompoundData();
        root.putInt("Version", LitematicaSchematic.SCHEMATIC_VERSION);
        root.putInt("MinecraftDataVersion", LitematicaSchematic.MINECRAFT_DATA_VERSION);
        root.putInt("SubVersion", LitematicaSchematic.SCHEMATIC_VERSION_SUB);
        root.put("Metadata", metadata);
        root.put("Regions", regions);

        return new LitematicaSchematic(null, root, FileType.LITEMATICA_SCHEMATIC);
    }

    private static void fail(String reason) {
        terminal = true;
        Configs.Core.WORK_SWITCH.setBooleanValue(false);
        System.out.println("[PRINTER_CI_TEST] FAIL " + reason);
    }
    //#endif
}
