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

import java.util.concurrent.atomic.AtomicBoolean;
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

    private static final AtomicBoolean REGISTERED = new AtomicBoolean();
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
                Configs.Placement.PLACE_IN_AIR.setBooleanValue(false);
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

    private static LitematicaSchematic createObserverSchematic() {
        LitematicaBlockStateContainer container = new LitematicaBlockStateContainer(1, 3, 1);
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState observer = Blocks.OBSERVER.defaultBlockState()
                .setValue(ObserverBlock.FACING, Direction.UP);
        container.set(0, 0, 0, stone);
        container.set(0, 1, 0, observer);
        container.set(0, 2, 0, stone);

        long now = System.currentTimeMillis();
        CompoundData metadata = new CompoundData();
        metadata.putString("Name", "Printer CI Observer");
        metadata.putString("Author", "Printer CI");
        metadata.putString("Description", "Automated 26.3 Observer placement regression test");
        metadata.putInt("RegionCount", 1);
        metadata.putInt("TotalVolume", 3);
        metadata.putInt("TotalBlocks", 3);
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
