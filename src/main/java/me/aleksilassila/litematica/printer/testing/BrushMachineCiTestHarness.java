package me.aleksilassila.litematica.printer.testing;

//#if MC >= 260300
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.util.FileType;
import fi.dy.masa.litematica.util.PositionUtils;
import fi.dy.masa.malilib.util.LayerMode;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.BlockMatchingType;
import me.aleksilassila.litematica.printer.utils.LitematicaUtils;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
//#if MC < 260300
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.gamerules.GameRules;
//#endif
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

//#endif

/**
 * Full-size regression for the uploaded 7x8x7 / 104-block brush-machine schematic.
 * The Printer places every block; only the integrated server's world is authoritative.
 */
public final class BrushMachineCiTestHarness {
    //#if MC >= 260300
    private static final String PROPERTY = "litematica.printer.brushMachineCiTest";
    private static final int MAX_TICKS = 7200;
    private static final BlockPos SCHEMATIC_ORIGIN = new BlockPos(8, 72, 8);
    private static final AtomicBoolean REGISTERED = new AtomicBoolean();

    private static boolean worldCreationStarted;
    private static boolean placementCreated;
    private static boolean placementAdded;
    private static LitematicaSchematic loadedSchematic;
    private static SchematicPlacement activePlacement;
    private static Map<String, Box> placementRegionBoxes;
    private static boolean environmentQueued;
    private static volatile boolean environmentPrepared;
    private static boolean started;
    private static boolean terminal;
    private static boolean readyBeforeActivation;
    private static int syncTicks;
    private static int ticks;
    private static int activationTick = -1;
    private static int postActivationTicks;
    private static int maxExtendedPistonsAfterActivation;
    private static int lastProgressLogTick;
    private static BlockPos marker;
    private static BlockPos leverPos;
    private static List<Target> targets = List.of();
    private static int minX, minY, minZ, maxX, maxY, maxZ;

    private BrushMachineCiTestHarness() {}

    public static void init() {
        if (!Boolean.getBoolean(PROPERTY) || !REGISTERED.compareAndSet(false, true)) return;
        System.out.println("[BRUSH_MACHINE_CI] HARNESS_ARMED");
        ClientTickEvents.END_CLIENT_TICK.register(BrushMachineCiTestHarness::onClientTick);
    }

    private static void onClientTick(Minecraft client) {
        if (terminal) return;
        ticks++;

        if (client.level == null || client.player == null) {
            if (!worldCreationStarted) createLocalCreativeWorld(client);
            if (ticks >= MAX_TICKS) fail("timed out creating integrated creative world");
            return;
        }

        if (!placementCreated) {
            try {
                createPlacement(client);
            } catch (Throwable throwable) {
                fail("could not load/place uploaded schematic: " + throwable);
                throwable.printStackTrace();
                return;
            }
        }

        if (!environmentPrepared) {
            prepareLocalWorld(client);
            if (ticks >= MAX_TICKS) fail("timed out preparing integrated server area");
            return;
        }

        if (!client.level.getBlockState(marker).is(Blocks.GOLD_BLOCK)) {
            if (ticks >= MAX_TICKS) fail("server setup marker did not synchronize to client");
            return;
        }

        if (syncTicks++ < 30) return;

        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || !server.isRunning()) {
            if (ticks >= MAX_TICKS) fail("integrated server stopped");
            return;
        }

        ServerLevel serverLevel = server.overworld();
        BlockState requiredLever = LitematicaUtils.getBlockState(leverPos);
        BlockState actualLever = serverLevel.getBlockState(leverPos);

        if (!started) {
            configurePrinter(client);
            started = true;
            System.out.println("[BRUSH_MACHINE_CI] PRINT_STARTED"
                    + " target_blocks=" + targets.size()
                    + " bounds=(" + minX + "," + minY + "," + minZ + ")->("
                    + maxX + "," + maxY + "," + maxZ + ")"
                    + " lever=" + leverPos
                    + " requiredLever=" + requiredLever);
        }

        Progress progress = inspect(serverLevel);
        if (!actualLever.is(Blocks.LEVER) || !actualLever.hasProperty(LeverBlock.POWERED)
                || !actualLever.getValue(LeverBlock.POWERED)) {
            if (progress.allOtherTargetsMatch && !readyBeforeActivation) {
                readyBeforeActivation = true;
                System.out.println("[BRUSH_MACHINE_CI] CONSTRUCTION_READY"
                        + " matched_other=" + progress.otherMatched + "/" + (targets.size() - 1)
                        + " lever_state=" + actualLever
                        + " tick=" + ticks);
            }
        } else {
            if (!readyBeforeActivation) {
                fail("lever became powered before a complete server-side construction"
                        + "; matched_other=" + progress.otherMatched + "/" + (targets.size() - 1)
                        + "; lever=" + actualLever);
                return;
            }
            if (BlockMatchingType.get(requiredLever, actualLever,
                    BlockStateProperties.POWERED) != BlockMatchingType.CORRECT) {
                fail("lever activated with incorrect face/facing state: required="
                        + requiredLever + " actual=" + actualLever);
                return;
            }
            if (progress.otherMatched != targets.size() - 1
                    || progress.matchedTotal != targets.size()) {
                fail("lever powered before all 104 server-side targets matched in the same tick"
                        + "; matched=" + progress.matchedTotal + "/" + targets.size()
                        + "; other=" + progress.otherMatched + "/" + (targets.size() - 1)
                        + "; lever=" + actualLever);
                return;
            }
            if (activationTick < 0) {
                activationTick = ticks;
                postActivationTicks = 0;
                maxExtendedPistonsAfterActivation = 0;
                System.out.println("[BRUSH_MACHINE_CI] SERVER_LEVER_ACTIVATED"
                        + " required=" + requiredLever
                        + " actual=" + actualLever
                        + " pre_activation_other=" + (targets.size() - 1) + "/" + (targets.size() - 1)
                        + " tick=" + ticks);
            }
        }

        if (activationTick >= 0) {
            postActivationTicks++;
            maxExtendedPistonsAfterActivation = Math.max(
                    maxExtendedPistonsAfterActivation, countExtendedPistons(serverLevel));
            if (postActivationTicks >= 40) {
                int extendedPistonsAtFinish = countExtendedPistons(serverLevel);
                int matchingAfterPower = inspect(serverLevel).matchedTotal;
                if (maxExtendedPistonsAfterActivation == 0) {
                    fail("lever powered but neither piston extended during the 40-tick activation window"
                            + "; lever=" + actualLever
                            + "; post_activation_matching=" + matchingAfterPower + "/" + targets.size());
                    return;
                }
                terminal = true;
                Configs.Core.WORK_SWITCH.setBooleanValue(false);
                System.out.println("[BRUSH_MACHINE_CI] PASS_BRUSH_MACHINE"
                        + " constructed_before_activation=" + targets.size() + "/" + targets.size()
                        + " lever=powered"
                        + " max_extended_pistons=" + maxExtendedPistonsAfterActivation
                        + " extended_pistons_at_finish=" + extendedPistonsAtFinish
                        + " post_activation_matching=" + matchingAfterPower + "/" + targets.size());
            }
            return;
        }

        if (ticks - lastProgressLogTick >= 200) {
            lastProgressLogTick = ticks;
            System.out.println("[BRUSH_MACHINE_CI] PROGRESS tick=" + ticks
                    + " matched=" + progress.matchedTotal + "/" + targets.size()
                    + " other=" + progress.otherMatched + "/" + (targets.size() - 1)
                    + " lever=" + actualLever);
        }

        if (ticks >= MAX_TICKS) {
            StringBuilder mismatches = new StringBuilder();
            int shown = 0;
            for (Target target : targets) {
                BlockState actual = serverLevel.getBlockState(target.pos());
                if (!target.required().equals(actual) && shown++ < 12) {
                    mismatches.append(" [").append(target.pos()).append(" required=")
                            .append(target.required()).append(" actual=").append(actual).append("]");
                }
            }
            fail("timed out before lever activation; matched=" + progress.matchedTotal + "/"
                    + targets.size() + " other=" + progress.otherMatched + "/"
                    + (targets.size() - 1) + " lever=" + actualLever + " mismatches=" + mismatches);
        }
    }

    private static void createLocalCreativeWorld(Minecraft client) {
        worldCreationStarted = true;
        try {
            LevelSettings settings = new LevelSettings(
                    "Brush Machine CI",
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
                    "brush-machine-ci-world",
                    settings,
                    options,
                    WorldPresets::createNormalWorldDimensions,
                    null
            );
            System.out.println("[BRUSH_MACHINE_CI] LOCAL_WORLD_CREATE_REQUESTED");
        } catch (Throwable throwable) {
            fail("could not create integrated creative world: " + throwable);
            throwable.printStackTrace();
        }
    }

    private static void createPlacement(Minecraft client) throws IOException {
        if (placementAdded) return;

        // Bootstrap registries before loading palette identifiers.
        SchematicWorldHandler.INSTANCE.setDynamicRegistryManager(
                net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));

        Path file = client.gameDirectory.toPath()
                .resolve("schematics")
                .resolve("ci-fluid-fixtures")
                .resolve("brush-machine.litematic");
        if (!Files.isRegularFile(file)) {
            throw new IOException("fixture missing: " + file);
        }

        loadedSchematic = SchematicHolder.getInstance().getOrLoad(file);
        if (loadedSchematic == null) throw new IllegalStateException("Litematica rejected " + file);
        if (loadedSchematic.getSubRegionCount() != 1) {
            throw new IllegalStateException("expected one sub-region, got "
                    + loadedSchematic.getSubRegionCount());
        }

        activePlacement = SchematicPlacement.createFor(
                loadedSchematic, SCHEMATIC_ORIGIN, "Brush Machine CI", true, true);
        DataManager.getSchematicPlacementManager().addSchematicPlacement(activePlacement, false);
        DataManager.getRenderLayerRange().setLayerMode(LayerMode.ALL, false);

        placementRegionBoxes = activePlacement.getSubRegionBoxes(
                SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED);
        if (placementRegionBoxes.size() != 1) {
            throw new IllegalStateException("expected one enabled placement box, got "
                    + placementRegionBoxes.size());
        }

        minX = minY = minZ = Integer.MAX_VALUE;
        maxX = maxY = maxZ = Integer.MIN_VALUE;
        for (Box box : placementRegionBoxes.values()) {
            BlockPos a = box.getPos1();
            BlockPos b = box.getPos2();
            minX = Math.min(minX, Math.min(a.getX(), b.getX()));
            minY = Math.min(minY, Math.min(a.getY(), b.getY()));
            minZ = Math.min(minZ, Math.min(a.getZ(), b.getZ()));
            maxX = Math.max(maxX, Math.max(a.getX(), b.getX()));
            maxY = Math.max(maxY, Math.max(a.getY(), b.getY()));
            maxZ = Math.max(maxZ, Math.max(a.getZ(), b.getZ()));
        }

        List<Target> decoded = new ArrayList<>();
        for (String regionName : loadedSchematic.getAreaSizes().keySet()) {
            BlockPos regionPos = loadedSchematic.getSubRegionPosition(regionName);
            BlockPos regionSize = loadedSchematic.getAreaSizes().get(regionName);
            LitematicaBlockStateContainer container = loadedSchematic.getSubRegionContainer(regionName);
            SubRegionPlacement subPlacement = activePlacement.getRelativeSubRegionPlacement(regionName);
            Box placementBox = placementRegionBoxes.get(regionName);

            if (regionPos == null || regionSize == null || container == null
                    || subPlacement == null || placementBox == null) {
                throw new IllegalStateException("incomplete schematic placement data for region " + regionName);
            }

            // This E2E fixture is deliberately placed without rotation or mirroring.
            // Use Litematica's own signed-size endpoint calculation so negative NBT
            // dimensions (the uploaded fixture has -7,-8,-7) map to the correct
            // positive container coordinates.
            if (!"NONE".equals(String.valueOf(activePlacement.getRotation()))
                    || !"NONE".equals(String.valueOf(activePlacement.getMirror()))
                    || !"NONE".equals(String.valueOf(subPlacement.getRotation()))
                    || !"NONE".equals(String.valueOf(subPlacement.getMirror()))) {
                throw new IllegalStateException("CI fixture placement unexpectedly transformed: "
                        + "mainRotation=" + activePlacement.getRotation()
                        + " mainMirror=" + activePlacement.getMirror()
                        + " subRotation=" + subPlacement.getRotation()
                        + " subMirror=" + subPlacement.getMirror());
            }

            BlockPos regionEnd = PositionUtils.getRelativeEndPositionFromAreaSize(regionSize).offset(regionPos);
            BlockPos regionMin = PositionUtils.getMinCorner(regionPos, regionEnd);
            BlockPos regionMax = PositionUtils.getMaxCorner(regionPos, regionEnd);

            int expectedMinX = SCHEMATIC_ORIGIN.getX() + regionMin.getX();
            int expectedMinY = SCHEMATIC_ORIGIN.getY() + regionMin.getY();
            int expectedMinZ = SCHEMATIC_ORIGIN.getZ() + regionMin.getZ();
            int expectedMaxX = SCHEMATIC_ORIGIN.getX() + regionMax.getX();
            int expectedMaxY = SCHEMATIC_ORIGIN.getY() + regionMax.getY();
            int expectedMaxZ = SCHEMATIC_ORIGIN.getZ() + regionMax.getZ();

            BlockPos boxA = placementBox.getPos1();
            BlockPos boxB = placementBox.getPos2();
            if (Math.min(boxA.getX(), boxB.getX()) != expectedMinX
                    || Math.min(boxA.getY(), boxB.getY()) != expectedMinY
                    || Math.min(boxA.getZ(), boxB.getZ()) != expectedMinZ
                    || Math.max(boxA.getX(), boxB.getX()) != expectedMaxX
                    || Math.max(boxA.getY(), boxB.getY()) != expectedMaxY
                    || Math.max(boxA.getZ(), boxB.getZ()) != expectedMaxZ) {
                throw new IllegalStateException("container-to-placement coordinate mapping mismatch"
                        + " region=" + regionName
                        + " regionPos=" + regionPos
                        + " regionSize=" + regionSize
                        + " derivedBounds=(" + expectedMinX + "," + expectedMinY + "," + expectedMinZ + ")->("
                        + expectedMaxX + "," + expectedMaxY + "," + expectedMaxZ + ")"
                        + " placementBox=" + placementBox);
            }

            var containerSize = container.getSize();
            if (containerSize.getX() != Math.abs(regionSize.getX())
                    || containerSize.getY() != Math.abs(regionSize.getY())
                    || containerSize.getZ() != Math.abs(regionSize.getZ())) {
                throw new IllegalStateException("container dimensions disagree with signed region size"
                        + " container=" + containerSize + " signedRegionSize=" + regionSize);
            }

            for (int y = 0; y < containerSize.getY(); y++) {
                for (int z = 0; z < containerSize.getZ(); z++) {
                    for (int x = 0; x < containerSize.getX(); x++) {
                        BlockState required = container.get(x, y, z);
                        if (!required.isAir()) {
                            BlockPos worldPos = SCHEMATIC_ORIGIN.offset(
                                    regionMin.getX() + x,
                                    regionMin.getY() + y,
                                    regionMin.getZ() + z);
                            decoded.add(new Target(worldPos.immutable(), required));
                        }
                    }
                }
            }

            System.out.println("[BRUSH_MACHINE_CI] REGION_COORDINATES"
                    + " name=" + regionName
                    + " regionPos=" + regionPos
                    + " signedSize=" + regionSize
                    + " containerSize=" + containerSize
                    + " minRelative=" + regionMin
                    + " mappedOrigin=" + SCHEMATIC_ORIGIN.offset(regionMin)
                    + " placementBox=" + placementBox);
        }

        decoded.sort(Comparator.comparingInt((Target t) -> t.pos().getY())
                .thenComparingInt(t -> t.pos().getZ()).thenComparingInt(t -> t.pos().getX()));
        targets = List.copyOf(decoded);
        if (targets.size() != 104) {
            throw new IllegalStateException("placed fixture decoded " + targets.size()
                    + " non-air targets from its block-state container; expected 104");
        }

        List<Target> levers = targets.stream().filter(t -> t.required().is(Blocks.LEVER)).toList();
        if (levers.size() != 1
                || !levers.get(0).required().getValue(LeverBlock.POWERED)) {
            throw new IllegalStateException("fixture must contain exactly one initially powered target lever: " + levers);
        }
        leverPos = levers.get(0).pos();
        marker = new BlockPos(maxX + 3, minY, maxZ + 3);
        placementAdded = true;
        placementCreated = true;

        System.out.println("[BRUSH_MACHINE_CI] PLACEMENT_READY"
                + " schematic=" + file.getFileName()
                + " regions=" + loadedSchematic.getSubRegionCount()
                + " volume=" + ((maxX - minX + 1) * (long) (maxY - minY + 1) * (maxZ - minZ + 1))
                + " non_air=" + targets.size()
                + " origin=" + SCHEMATIC_ORIGIN
                + " bounds=(" + minX + "," + minY + "," + minZ + ")->("
                + maxX + "," + maxY + "," + maxZ + ")");
    }

    private static void prepareLocalWorld(Minecraft client) {
        if (environmentQueued) return;
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || !server.isRunning()) return;
        ServerLevel level = server.overworld();
        ServerPlayer player = server.getPlayerList().getPlayer(client.player.getUUID());
        if (level == null || player == null) return;

        environmentQueued = true;
        server.execute(() -> {
            try {
                for (int x = minX - 2; x <= maxX + 2; x++) {
                    for (int z = minZ - 2; z <= maxZ + 2; z++) {
                        for (int y = minY; y <= maxY + 3; y++) {
                            level.setBlockAndUpdate(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
                        }
                        level.setBlockAndUpdate(new BlockPos(x, minY - 1, z), Blocks.STONE.defaultBlockState());
                    }
                }
                level.setBlockAndUpdate(marker, Blocks.GOLD_BLOCK.defaultBlockState());

                player.getAbilities().mayfly = true;
                player.getAbilities().flying = true;
                player.onUpdateAbilities();
                var range = player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE);
                if (range != null) range.setBaseValue(32.0);

                double centerX = (minX + maxX + 1) * 0.5;
                double centerZ = (minZ + maxZ + 1) * 0.5;
                player.teleportTo(centerX, maxY + 2.5, centerZ + 2.0);
                environmentPrepared = true;
                System.out.println("[BRUSH_MACHINE_CI] SERVER_WORLD_PREPARED"
                        + " player=" + player.getUUID()
                        + " floorY=" + (minY - 1)
                        + " marker=" + marker
                        + " interactionRange=32");
            } catch (Throwable throwable) {
                fail("could not prepare server world: " + throwable);
                throwable.printStackTrace();
            }
        });
    }

    private static void configurePrinter(Minecraft client) {
        Configs.Core.WORK_RANGE.setDoubleValue(16.0);
        Configs.Core.LAG_CHECK.setBooleanValue(false);
        Configs.Core.CLASSIFY_BY_BLOCK.setBooleanValue(false);
        Configs.Core.WORK_SWITCH.setBooleanValue(true);
        Configs.Print.ENABLED.setBooleanValue(true);
        Configs.Print.PRINT_ICE_FOR_WATER.setBooleanValue(false);
        Configs.Print.PLACE_IN_AIR.setBooleanValue(false);
        Configs.Print.BREAK_EXTRA_BLOCK.setBooleanValue(false);
        Configs.Placement.PRINT_USE_PACKET.setBooleanValue(true);
        Configs.Placement.PLACE_INTERVAL.setIntegerValue(1);
        Configs.Placement.PLACE_BLOCKS_PER_TICK.setIntegerValue(1);

        var range = client.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE);
        if (range != null) range.setBaseValue(32.0);
        client.player.getAbilities().mayfly = true;
        client.player.getAbilities().flying = true;
    }

    private static Progress inspect(ServerLevel level) {
        int matched = 0;
        int otherMatched = 0;
        for (Target target : targets) {
            BlockState actual = level.getBlockState(target.pos());
            boolean isLever = target.pos().equals(leverPos);
            boolean correct;
            if (isLever && actual.is(Blocks.LEVER)) {
                correct = BlockMatchingType.get(target.required(), actual,
                        BlockStateProperties.POWERED) == BlockMatchingType.CORRECT;
            } else {
                correct = target.required().equals(actual);
            }
            if (correct) {
                matched++;
                if (!isLever) otherMatched++;
            } else if (!isLever) {
                // Count every non-lever schematic block exactly; no state weakening for fluids.
            }
        }

        // Construction is complete when every non-control target matches.
        // The lever can still be absent at this instant; the printer must place it
        // OFF first and only then perform the requested ON interaction.
        return new Progress(matched, otherMatched, otherMatched == targets.size() - 1);
    }

    private static int countExtendedPistons(ServerLevel level) {
        int count = 0;
        for (Target target : targets) {
            BlockState actual = level.getBlockState(target.pos());
            if ((actual.is(Blocks.PISTON) || actual.is(Blocks.STICKY_PISTON))
                    && actual.getValue(PistonBaseBlock.EXTENDED)) {
                count++;
            }
        }
        return count;
    }

    private static void fail(String reason) {
        terminal = true;
        Configs.Core.WORK_SWITCH.setBooleanValue(false);
        System.out.println("[BRUSH_MACHINE_CI] FAIL " + reason);
    }

    private record Target(BlockPos pos, BlockState required) {}
    private record Progress(int matchedTotal, int otherMatched, boolean allOtherTargetsMatch) {}
    //#else
    //$$ public static void init() {
    //$$ }
    //#endif
}
