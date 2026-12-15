package me.aleksilassila.litematica.printer.testing;

//#if MC >= 260300
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.util.FileType;
import fi.dy.masa.malilib.util.LayerMode;
import fi.dy.masa.malilib.util.data.tag.CompoundData;
import fi.dy.masa.malilib.util.data.tag.ListData;
import fi.dy.masa.malilib.util.data.tag.LongArrayData;
import fi.dy.masa.malilib.util.data.tag.util.DataTypeUtils;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.LitematicaUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.util.concurrent.atomic.AtomicBoolean;

//#if MC < 260300
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.gamerules.GameRules;
//#endif
//#endif

/**
 * CI-only real Printer placement test.
 *
 * It creates a temporary local creative single-player world, prepares one
 * supported Observer target, enables the actual Printer module, and verifies
 * the state received back from the integrated server.
 */
public final class PrinterCiTestHarness {
    private static final String PROPERTY = "litematica.printer.ciTest";

    //#if MC >= 260300
    private static final BlockPos PLACEMENT_ORIGIN = new BlockPos(0, 64, 0);
    private static final BlockPos TARGET = new BlockPos(0, 65, 0);
    private static final BlockPos SUPPORT = TARGET.below();
    private static final BlockPos READY_MARKER = new BlockPos(4, 64, 0);
    private static final int MAX_TICKS = 1800;

    private static final AtomicBoolean REGISTERED = new AtomicBoolean();
    private static boolean worldCreationStarted;
    private static boolean environmentSetupQueued;
    private static volatile boolean environmentPrepared;
    private static boolean placementCreated;
    private static boolean terminal;
    private static boolean serverObserverSeen;
    private static boolean postPlaceDiagnosticLogged;
    private static int clientSyncTicks;
    private static int worldSyncTicks;
    private static int placementStartTick;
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
        if (terminal) return;
        ticks++;

        if (client.level == null || client.player == null) {
            if (!worldCreationStarted) {
                createLocalCreativeWorld(client);
            }
            if (ticks >= MAX_TICKS) {
                fail("timed out creating the local integrated test world");
            }
            return;
        }

        if (!environmentPrepared) {
            prepareLocalWorld(client);
            if (ticks >= MAX_TICKS) {
                fail("timed out preparing the local Observer test area");
            }
            return;
        }

        if (!client.level.getBlockState(READY_MARKER).is(Blocks.GOLD_BLOCK)) {
            if (ticks >= MAX_TICKS) {
                fail("integrated server did not synchronize the ready marker to the client");
            }
            return;
        }

        // The server teleported the local player while preparing the world.
        // Give the teleport confirmation and movement state time to round-trip
        // before sending the Printer's rotation + interaction packet pair.
        if (worldSyncTicks < 20) {
            worldSyncTicks++;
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

                // A deterministic test must not inherit a per-world Litematica
                // render slice. Printer requires schematic membership and applies
                // the active render range to every candidate.
                DataManager.getRenderLayerRange().setLayerMode(LayerMode.ALL, false);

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
                placementStartTick = ticks;
                System.out.println("[PRINTER_CI_TEST] PLACEMENT_READY target=" + TARGET
                        + " support=" + SUPPORT + " requiredFacing=UP");
                System.out.println("[PRINTER_CI_TEST] SCOPE_DIAGNOSTIC"
                        + " layerMode=" + DataManager.getRenderLayerRange().getLayerMode()
                        + " placements=" + DataManager.getSchematicPlacementManager()
                                .getAllSchematicsPlacements().size()
                        + " schematicBlock=" + LitematicaUtils.isSchematicBlock(TARGET)
                        + " renderRange=" + LitematicaUtils.isPositionWithinRange(TARGET)
                        + " selectionRange=" + ConfigUtils.isPositionInSelectionRange(
                                client.player, TARGET, Configs.Print.PRINT_SELECTION_TYPE, true)
                        + " effectiveRange=" + ConfigUtils.getEffectiveRange()
                        + " canInteract=" + PlayerUtils.canInteracted(TARGET)
                        + " requiredState=" + LitematicaUtils.getBlockState(TARGET));
            } catch (Throwable throwable) {
                fail("could not create/load the schematic placement: " + throwable);
                throwable.printStackTrace();
                return;
            }
        }

        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || !server.isRunning()) {
            if (ticks >= MAX_TICKS) fail("integrated server stopped before Observer verification");
            return;
        }

        // The client may show the predicted block state before the integrated
        // server has accepted or corrected the placement. Only server-world
        // state is authoritative for this regression test.
        BlockState serverActual = server.overworld().getBlockState(TARGET);
        BlockState clientActual = client.level.getBlockState(TARGET);
        if (!postPlaceDiagnosticLogged && ticks - placementStartTick >= 20) {
            ServerPlayer serverPlayer = server.getPlayerList().getPlayer(client.player.getUUID());
            postPlaceDiagnosticLogged = true;
            System.out.println("[PRINTER_CI_TEST] PLAYER_SYNC_DIAGNOSTIC"
                    + " clientPos=" + client.player.position()
                    + " clientYaw=" + client.player.getYRot()
                    + " clientPitch=" + client.player.getXRot()
                    + " serverPos=" + (serverPlayer == null ? "missing" : serverPlayer.position())
                    + " serverYaw=" + (serverPlayer == null ? "missing" : serverPlayer.getYRot())
                    + " serverPitch=" + (serverPlayer == null ? "missing" : serverPlayer.getXRot())
                    + " serverHand=" + (serverPlayer == null ? "missing" : serverPlayer.getMainHandItem()));
        }
        if (serverActual.is(Blocks.OBSERVER)) {
            Direction serverFacing = serverActual.getValue(ObserverBlock.FACING);
            Direction clientFacing = clientActual.is(Blocks.OBSERVER)
                    ? clientActual.getValue(ObserverBlock.FACING) : null;
            if (serverFacing != Direction.UP) {
                fail("integrated server confirmed observer facing=" + serverFacing
                        + ", expected=UP; clientFacing=" + clientFacing);
                return;
            }

            if (!serverObserverSeen) {
                serverObserverSeen = true;
                System.out.println("[PRINTER_CI_TEST] SERVER_OBSERVER facing=up"
                        + " initialClientFacing=" + clientFacing + " target=" + TARGET);
            }

            // Local prediction can briefly disagree with the integrated server.
            // Require the client level to converge before considering placement complete.
            if (clientFacing == Direction.UP) {
                terminal = true;
                Configs.Core.WORK_SWITCH.setBooleanValue(false);
                System.out.println("[PRINTER_CI_TEST] PASS_OBSERVER"
                        + " serverFacing=up clientFacing=up target=" + TARGET);
            } else if (++clientSyncTicks >= 40) {
                fail("server confirmed observer facing=UP but client state did not converge"
                        + " within 40 ticks; clientFacing=" + clientFacing);
            }
            return;
        }

        if (ticks >= MAX_TICKS) {
            ServerPlayer testPlayer = server.getPlayerList().getPlayer(client.player.getUUID());
            String serverPlayerState = testPlayer == null ? "missing"
                    : "pos=(" + testPlayer.getX() + "," + testPlayer.getY() + "," + testPlayer.getZ() + ")"
                    + " look=(yaw=" + testPlayer.getYRot() + ",pitch=" + testPlayer.getXRot() + ")"
                    + " hand=" + testPlayer.getMainHandItem();
            String clientPlayerState = "pos=(" + client.player.getX() + "," + client.player.getY() + "," + client.player.getZ() + ")"
                    + " look=(yaw=" + client.player.getYRot() + ",pitch=" + client.player.getXRot() + ")"
                    + " hand=" + client.player.getMainHandItem();
            fail("timed out waiting for integrated-server Observer placement; serverActual="
                    + serverActual + " clientActual=" + clientActual
                    + " serverPlayer={" + serverPlayerState + "} clientPlayer={" + clientPlayerState + "}");
        }
    }

    private static void createLocalCreativeWorld(Minecraft client) {
        worldCreationStarted = true;
        try {
            LevelSettings settings = new LevelSettings(
                    "Printer CI",
                    GameType.CREATIVE,
                    //#if MC >= 260300
//$$ new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false),
//$$ true,
//$$ WorldDataConfiguration.DEFAULT
                    //#else
                    false,
                    Difficulty.PEACEFUL,
                    true,
                    new GameRules(FeatureFlags.DEFAULT_FLAGS),
                    WorldDataConfiguration.DEFAULT
                    //#endif
            );
            WorldOptions options = WorldOptions.defaultWithRandomSeed()
                    .withStructures(false)
                    .withBonusChest(false);
            client.createWorldOpenFlows().createFreshLevel(
                    "printer-ci-world",
                    settings,
                    options,
                    WorldPresets::createNormalWorldDimensions,
                    null
            );
            System.out.println("[PRINTER_CI_TEST] LOCAL_WORLD_CREATE_REQUESTED");
        } catch (Throwable throwable) {
            fail("could not start local integrated world creation: " + throwable);
            throwable.printStackTrace();
        }
    }

    private static void prepareLocalWorld(Minecraft client) {
        if (environmentSetupQueued) return;
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || !server.isRunning()) return;

        ServerLevel serverLevel = server.overworld();
        ServerPlayer serverPlayer = server.getPlayerList().getPlayer(client.player.getUUID());
        if (serverLevel == null || serverPlayer == null) return;

        environmentSetupQueued = true;
        server.execute(() -> {
            try {
                // A one-block-lower floor, a clickable block above the target, and a marker.
                // The player's eye ray points upward into the support block's bottom face.
                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 4; z++) {
                        serverLevel.setBlockAndUpdate(
                                new BlockPos(x, 62, z),
                                Blocks.STONE.defaultBlockState()
                        );
                    }
                }
                // Keep the complete player body and the vertical placement ray clear.
                // Only the floor and the support block should be solid around the target.
                for (int x = -1; x <= 1; x++) {
                    for (int y = 63; y <= 65; y++) {
                        for (int z = -1; z <= 1; z++) {
                            serverLevel.setBlockAndUpdate(
                                    new BlockPos(x, y, z),
                                    Blocks.AIR.defaultBlockState()
                            );
                        }
                    }
                }
                // Normal world generation may leave stone at the target. The printer
                // intentionally does not break arbitrary wrong blocks by default, so
                // make the placement cell deterministic before testing the real workflow.
                serverLevel.setBlockAndUpdate(TARGET, Blocks.AIR.defaultBlockState());
                if (!serverLevel.getBlockState(TARGET).isAir()) {
                    throw new IllegalStateException("could not clear Observer target: "
                            + serverLevel.getBlockState(TARGET));
                }
                serverLevel.setBlockAndUpdate(SUPPORT, Blocks.STONE.defaultBlockState());
                serverLevel.setBlockAndUpdate(READY_MARKER, Blocks.GOLD_BLOCK.defaultBlockState());

                // An upward-facing Observer is placed from above while looking down.
                // Keep the creative player aloft so the test's vertical interaction
                // ray is not obstructed by a floor block.
                serverPlayer.getAbilities().mayfly = true;
                serverPlayer.getAbilities().flying = true;
                serverPlayer.onUpdateAbilities();
                serverPlayer.teleportTo(0.5, 68.0, 0.5);
                environmentPrepared = true;
                System.out.println("[PRINTER_CI_TEST] LOCAL_WORLD_PREPARED player="
                        + serverPlayer.getUUID() + " support=" + SUPPORT);
            } catch (Throwable throwable) {
                fail("could not prepare integrated-server test blocks: " + throwable);
                throwable.printStackTrace();
            }
        });
        System.out.println("[PRINTER_CI_TEST] LOCAL_WORLD_SETUP_QUEUED");
    }

    private static LitematicaSchematic createObserverSchematic() {
        LitematicaBlockStateContainer container = new LitematicaBlockStateContainer(1, 3, 1);
        BlockState observer = Blocks.OBSERVER.defaultBlockState()
                .setValue(ObserverBlock.FACING, Direction.UP);
        container.set(0, 0, 0, Blocks.STONE.defaultBlockState());
        container.set(0, 1, 0, observer);

        long now = System.currentTimeMillis();
        CompoundData metadata = new CompoundData();
        metadata.putString("Name", "Printer CI Observer");
        metadata.putString("Author", "Printer CI");
        metadata.putString("Description", "Automated 26.3 local Printer placement test");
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
