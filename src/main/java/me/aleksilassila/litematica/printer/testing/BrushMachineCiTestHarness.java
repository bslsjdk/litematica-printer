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
import me.aleksilassila.litematica.printer.handler.ModuleManager;
import me.aleksilassila.litematica.printer.printer.PrinterBox;
import me.aleksilassila.litematica.printer.enums.RadiusShapeType;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import me.aleksilassila.litematica.printer.mixin.printer.litematica.InventoryUtilsAccessor;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
//#if MC < 260300
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.gamerules.GameRules;
//#endif
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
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
    private static volatile boolean approachQueued;
    private static volatile boolean approachComplete;
    private static List<Vec3> safeApproachRoute = List.of();
    private static int safeApproachIndex;
    private static boolean started;
    private static boolean reachabilityLogged;
    private static int approachSettleTicks;
    private static boolean terminal;
    private static int syncTicks;
    private static int ticks;
    private static int stableTicks;
    private static int lastProgressLogTick;
    private static BlockPos marker;
    private static List<Target> targets = List.of();
    private static List<Target> buildTargets = List.of();
    private static int minX, minY, minZ, maxX, maxY, maxZ;

    private BrushMachineCiTestHarness() {}

    public static void init() {
        if (!Boolean.getBoolean(PROPERTY) || !REGISTERED.compareAndSet(false, true)) return;
        System.out.println("[BRUSH_MACHINE_CI] HARNESS_ARMED mode=fluid-stability controls-skipped");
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

        // Record the remote starting state, then enable the Printer before moving.
        // This tests whether the live search box discovers newly reachable targets as
        // the player approaches, instead of merely testing a stationary close position.
        if (!started) {
            try {
                logApproachReachability(client, "START");
                configurePrinter(client);
            } catch (Throwable throwable) {
                fail("could not configure creative pick-block slots: " + throwable);
                throwable.printStackTrace();
                return;
            }
            started = true;
            System.out.println("[BRUSH_MACHINE_CI] FLUID_PRINT_STARTED"
                    + " phase=active-safe-approach"
                    + " total_targets=" + targets.size()
                    + " build_targets=" + buildTargets.size()
                    + " excluded_tnt_and_lever=2"
                    + " bounds=(" + minX + "," + minY + "," + minZ + ")->("
                    + maxX + "," + maxY + "," + maxZ + ")");
        }

        if (!approachComplete) {
            advanceSafeApproach(client, server);
            return;
        }

        if (!reachabilityLogged && ++approachSettleTicks >= 5) {
            // Let the final server teleport reach the client and allow one final
            // Module tick to publish the scan box before comparing its coverage.
            logApproachReachability(client, "COMPLETE");
            reachabilityLogged = true;
        }

        Progress progress = inspect(serverLevel);
        if (progress.matchedTotal() == progress.total()) {
            stableTicks++;
            if (stableTicks == 1) {
                System.out.println("[BRUSH_MACHINE_CI] BUILD_TARGETS_MATCHED"
                        + " matched=" + progress.matchedTotal() + "/" + progress.total()
                        + " tick=" + ticks);
            }
        } else {
            stableTicks = 0;
        }

        if (ticks - lastProgressLogTick >= 200) {
            lastProgressLogTick = ticks;
            System.out.println("[BRUSH_MACHINE_CI] PROGRESS tick=" + ticks
                    + " matched=" + progress.matchedTotal() + "/" + progress.total()
                    + " stable_ticks=" + stableTicks);
        }

        if (stableTicks >= 40) {
            String fluidSummary = summarizeFluidTargets(serverLevel);
            terminal = true;
            Configs.Core.WORK_SWITCH.setBooleanValue(false);
            System.out.println("[BRUSH_MACHINE_CI] PASS_FLUID_STABILITY"
                    + " matched_targets=" + progress.matchedTotal() + "/" + progress.total()
                    + " stable_ticks=" + stableTicks
                    + " " + fluidSummary);
            return;
        }

        if (ticks >= MAX_TICKS) {
            StringBuilder mismatches = new StringBuilder();
            Map<String, Integer> mismatchCounts = new java.util.TreeMap<>();
            int shown = 0;
            for (Target target : buildTargets) {
                BlockState actual = serverLevel.getBlockState(target.pos());
                if (!target.required().equals(actual)) {
                    String blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(target.required().getBlock()));
                    mismatchCounts.merge(blockId, 1, Integer::sum);
                    if (shown++ < buildTargets.size()) {
                        mismatches.append(" [").append(target.pos()).append(" required=")
                                .append(target.required()).append(" actual=").append(actual);
                        if (target.required().is(Blocks.LAVA)
                                && (actual.is(Blocks.OBSIDIAN) || actual.is(Blocks.COBBLESTONE)
                                || actual.is(Blocks.STONE))) {
                            mismatches.append(" LAVA_CONVERTED_TO_SOLID");
                        }
                        mismatches.append("]");
                    }
                }
            }
            fail("timed out waiting for stable non-control build; matched="
                    + progress.matchedTotal() + "/" + progress.total()
                    + " stable_ticks=" + stableTicks
                    + " fluid_summary=" + summarizeFluidTargets(serverLevel)
                    + " mismatch_counts=" + mismatchCounts
                    + " mismatches=" + mismatches);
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

        long leverCount = targets.stream().filter(t -> t.required().is(Blocks.LEVER)).count();
        long tntCount = targets.stream().filter(t -> t.required().is(Blocks.TNT)).count();
        if (leverCount != 1 || tntCount != 1) {
            throw new IllegalStateException("fluid regression expected exactly one lever and one TNT target; "
                    + "lever=" + leverCount + " tnt=" + tntCount);
        }
        buildTargets = targets.stream()
                .filter(t -> !t.required().is(Blocks.LEVER) && !t.required().is(Blocks.TNT))
                .toList();
        if (buildTargets.size() != 102) {
            throw new IllegalStateException("expected 102 non-control targets, got " + buildTargets.size());
        }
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
        // Establish the configured work radius and keep the printer disabled
        // before the player begins the diagnostic approach.
        Configs.Core.WORK_SWITCH.setBooleanValue(false);
        Configs.Core.WORK_RANGE.setDoubleValue(16.0);
        server.execute(() -> {
            try {
                for (int x = minX - 2; x <= maxX + 2; x++) {
                    for (int z = minZ - 2; z <= maxZ + 2; z++) {
                        for (int y = minY; y <= maxY + 5; y++) {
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
                double startX = centerX - 24.0;
                double startZ = centerZ + 2.0;
                double flightY = 192.0; // safely above this fixture on all supported 1.18+ test targets
                double targetY = maxY + 2.5; // exactly match the original close-start test position

                // Search the already-cleared apron for a collision-free descent column.
                // A fixed column can cross naturally generated trees or terrain even
                // when the final printer position itself is clear.
                Vec3 routeStart = new Vec3(startX, flightY, startZ);
                Vec3 routeTarget = new Vec3(centerX, targetY, startZ);
                var startBox = player.getBoundingBox().move(
                        startX - player.getX(), flightY - player.getY(), startZ - player.getZ());
                if (!level.noCollision(player, startBox)) {
                    throw new IllegalStateException("safe approach start is obstructed at " + routeStart);
                }

                List<BlockPos> descentCandidates = new ArrayList<>();
                for (int x = minX - 4; x <= maxX + 4; x++) {
                    for (int z = minZ - 4; z <= maxZ + 4; z++) {
                        descentCandidates.add(new BlockPos(x, 0, z));
                    }
                }
                descentCandidates.sort(Comparator.comparingDouble(pos ->
                        Math.abs(pos.getX() + 0.5 - centerX) + Math.abs(pos.getZ() + 0.5 - startZ)));

                List<Vec3> plannedRoute = null;
                Vec3 chosenDescent = null;
                int checkedColumns = 0;
                for (BlockPos candidate : descentCandidates) {
                    checkedColumns++;
                    Vec3 highColumn = new Vec3(candidate.getX() + 0.5, flightY, candidate.getZ() + 0.5);
                    Vec3 lowColumn = new Vec3(candidate.getX() + 0.5, targetY, candidate.getZ() + 0.5);
                    List<Vec3> candidateRoute = new ArrayList<>();

                    boolean safe = appendCollisionCheckedSegment(level, player, candidateRoute,
                            routeStart, highColumn);
                    if (safe) {
                        safe = appendCollisionCheckedSegment(level, player, candidateRoute,
                                highColumn, lowColumn);
                    }
                    if (safe) {
                        safe = appendCollisionCheckedSegment(level, player, candidateRoute,
                                lowColumn, routeTarget);
                    }

                    if (safe) {
                        plannedRoute = candidateRoute;
                        chosenDescent = lowColumn;
                        break;
                    }
                }

                if (plannedRoute == null || plannedRoute.isEmpty()) {
                    throw new IllegalStateException("no collision-free approach found in cleared apron; "
                            + "checked_columns=" + checkedColumns
                            + " apron=(" + (minX - 4) + ".." + (maxX + 4)
                            + "," + (minZ - 4) + ".." + (maxZ + 4) + ")");
                }

                safeApproachRoute = List.copyOf(plannedRoute);
                safeApproachIndex = 0;
                approachComplete = false;
                player.teleportTo(startX, flightY, startZ);
                environmentPrepared = true;
                System.out.println("[BRUSH_MACHINE_CI] SAFE_APPROACH_PLANNED"
                        + " start=" + routeStart
                        + " descent=" + chosenDescent
                        + " target=" + routeTarget
                        + " checked_columns=" + checkedColumns
                        + " waypoints=" + safeApproachRoute.size()
                        + " step=0.5 collision_checked=true destructive_actions=0");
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

    private static void logApproachReachability(Minecraft client, String stage) {
        if (client.player == null) {
            System.out.println("[BRUSH_MACHINE_CI] APPROACH_REACHABILITY stage=" + stage + " player_missing=true");
            return;
        }
        Vec3 eye = client.player.getEyePosition();
        int reachable = 0;
        int reachableOutsideScanBox = 0;
        List<BlockPos> unreachable = new ArrayList<>();
        List<BlockPos> outsideScanBox = new ArrayList<>();
        double range = Configs.Core.WORK_RANGE.getDoubleValue();
        RadiusShapeType shape = Configs.Core.ITERATOR_SHAPE.getOptionListValue() instanceof RadiusShapeType value
                ? value : RadiusShapeType.SPHERE;
        var printerBoxRef = ModuleManager.PRINT.getBox();
        PrinterBox scanBox = printerBoxRef == null ? null : printerBoxRef.get();
        for (Target target : buildTargets) {
            if (PlayerUtils.canInteracted(target.pos(), eye, range, shape)) {
                reachable++;
                if (scanBox == null || !scanBox.contains(target.pos())) {
                    reachableOutsideScanBox++;
                    outsideScanBox.add(target.pos());
                }
            } else {
                unreachable.add(target.pos());
            }
        }
        String scanBounds = scanBox == null ? "none"
                : "(" + scanBox.minX + "," + scanBox.minY + "," + scanBox.minZ + ")->("
                + scanBox.maxX + "," + scanBox.maxY + "," + scanBox.maxZ + ")";
        System.out.println("[BRUSH_MACHINE_CI] APPROACH_REACHABILITY"
                + " stage=" + stage
                + " player=(" + client.player.getX() + "," + client.player.getY() + "," + client.player.getZ() + ")"
                + " eye=" + eye
                + " workRange=" + range
                + " shape=" + shape
                + " reachable=" + reachable + "/" + buildTargets.size()
                + " reachableOutsideScanBox=" + reachableOutsideScanBox
                + " scanBox=" + scanBounds
                + " outsideScanBox=" + outsideScanBox
                + " unreachable=" + unreachable);
    }

    private static boolean appendCollisionCheckedSegment(
            ServerLevel level,
            ServerPlayer player,
            List<Vec3> output,
            Vec3 start,
            Vec3 end
    ) {
        double distance = start.distanceTo(end);
        if (distance < 1.0E-7) return true;
        int steps = Math.max(1, (int) Math.ceil(distance / 0.5));
        AABB currentBox = player.getBoundingBox().move(
                start.x - player.getX(), start.y - player.getY(), start.z - player.getZ());
        Vec3 previous = start;
        for (int i = 1; i <= steps; i++) {
            double t = i / (double) steps;
            Vec3 next = new Vec3(
                    start.x + (end.x - start.x) * t,
                    start.y + (end.y - start.y) * t,
                    start.z + (end.z - start.z) * t);
            AABB nextBox = currentBox.move(
                    next.x - previous.x, next.y - previous.y, next.z - previous.z);
            if (!level.noCollision(player, nextBox)) return false;
            output.add(next);
            currentBox = nextBox;
            previous = next;
        }
        return true;
    }

    private static void advanceSafeApproach(Minecraft client, IntegratedServer server) {
        if (approachQueued || approachComplete || safeApproachIndex >= safeApproachRoute.size()) return;
        approachQueued = true;
        server.execute(() -> {
            try {
                ServerPlayer player = server.getPlayerList().getPlayer(client.player.getUUID());
                if (player == null) {
                    fail("player disappeared during safe approach");
                    return;
                }
                Vec3 next = safeApproachRoute.get(safeApproachIndex);
                var nextBox = player.getBoundingBox().move(
                        next.x - player.getX(), next.y - player.getY(), next.z - player.getZ());
                if (!server.overworld().noCollision(player, nextBox)) {
                    fail("safe approach became obstructed at " + next);
                    return;
                }

                player.teleportTo(next.x, next.y, next.z);
                safeApproachIndex++;
                if (safeApproachIndex >= safeApproachRoute.size()) {
                    approachComplete = true;
                    System.out.println("[BRUSH_MACHINE_CI] SAFE_APPROACH_COMPLETE"
                            + " waypoints=" + safeApproachIndex
                            + " final=(" + next.x + "," + next.y + "," + next.z + ")"
                            + " destructive_actions=0");
                } else if (safeApproachIndex % 40 == 0) {
                    System.out.println("[BRUSH_MACHINE_CI] SAFE_APPROACH_PROGRESS"
                            + " waypoint=" + safeApproachIndex + "/" + safeApproachRoute.size()
                            + " pos=(" + next.x + "," + next.y + "," + next.z + ")");
                }
            } catch (Throwable throwable) {
                fail("safe approach failed: " + throwable);
                throwable.printStackTrace();
            } finally {
                approachQueued = false;
            }
        });
    }

    private static void configurePrinter(Minecraft client) {
        // The harness uses a fresh creative player. Litematica's parsed pick-block
        // slot list can be empty in CI, preventing creative item switching.
        List<Integer> pickableSlots = InventoryUtilsAccessor.getPICK_BLOCKABLE_SLOTS();
        if (pickableSlots == null) {
            throw new IllegalStateException("Litematica pick-block slot list is null");
        }
        pickableSlots.clear();
        for (int slot = 0; slot < 9; slot++) pickableSlots.add(slot);
        if (pickableSlots.size() != 9) {
            throw new IllegalStateException("could not enable all 9 creative pick-block slots: " + pickableSlots);
        }

        // This run validates fluids and structure without touching either control block.
        Configs.Print.PRINT_SKIP.setBooleanValue(true);
        Configs.Print.PRINT_SKIP_LIST.setStrings(List.of("minecraft:lever", "minecraft:tnt"));

        Configs.Core.WORK_RANGE.setDoubleValue(16.0);
        Configs.Core.LAG_CHECK.setBooleanValue(false);
        Configs.Core.CLASSIFY_BY_BLOCK.setBooleanValue(false);
        Configs.Core.WORK_SWITCH.setBooleanValue(true);
        Configs.Print.ENABLED.setBooleanValue(true);
        Configs.Print.PRINT_ICE_FOR_WATER.setBooleanValue(false);
        // Match the mod's default: non-support actions may target their own air cell.
        // Actions marked requiresSupport still use a real neighboring support face.
        Configs.Print.PLACE_IN_AIR.setBooleanValue(true);
        Configs.Print.BREAK_EXTRA_BLOCK.setBooleanValue(false);
        Configs.Print.BREAK_WRONG_BLOCK.setBooleanValue(false);
        Configs.Print.BREAK_WRONG_STATE_BLOCK.setBooleanValue(false);
        // Exercise the normal vanilla interaction/prediction path (the mod default).
        // The integrated server remains authoritative in inspect(serverLevel), so client
        // prediction cannot turn a rejected fluid interaction into a false PASS.
        Configs.Placement.PRINT_USE_PACKET.setBooleanValue(false);
        Configs.Placement.PLACE_INTERVAL.setIntegerValue(1);
        Configs.Placement.PLACE_BLOCKS_PER_TICK.setIntegerValue(1);

        var range = client.player.getAttribute(Attributes.BLOCK_INTERACTION_RANGE);
        if (range != null) range.setBaseValue(32.0);
        client.player.getAbilities().mayfly = true;
        client.player.getAbilities().flying = true;

        System.out.println("[BRUSH_MACHINE_CI] PICK_BLOCK_SLOTS_READY slots=" + pickableSlots
                + " placeInAir=" + Configs.Print.PLACE_IN_AIR.getBooleanValue()
                + " skipped=[minecraft:lever,minecraft:tnt]");
    }

    private static Progress inspect(ServerLevel level) {
        int matched = 0;
        for (Target target : buildTargets) {
            if (target.required().equals(level.getBlockState(target.pos()))) matched++;
        }
        return new Progress(matched, buildTargets.size());
    }

    private static String summarizeFluidTargets(ServerLevel level) {
        int waterSourceExpected = 0, waterSourceMatched = 0;
        int waterFlowingExpected = 0, waterFlowingMatched = 0;
        int lavaSourceExpected = 0, lavaSourceMatched = 0;
        int lavaFlowingExpected = 0, lavaFlowingMatched = 0;
        int waterloggedExpected = 0, waterloggedMatched = 0;
        int lavaToObsidian = 0, lavaToCobblestone = 0, lavaToStone = 0;

        for (Target target : targets) {
            BlockState required = target.required();
            BlockState actual = level.getBlockState(target.pos());
            boolean exact = required.equals(actual);

            if (required.is(Blocks.WATER)) {
                if (required.getValue(LiquidBlock.LEVEL) == 0) {
                    waterSourceExpected++;
                    if (exact) waterSourceMatched++;
                } else {
                    waterFlowingExpected++;
                    if (exact) waterFlowingMatched++;
                }
            } else if (required.is(Blocks.LAVA)) {
                if (required.getValue(LiquidBlock.LEVEL) == 0) {
                    lavaSourceExpected++;
                    if (exact) lavaSourceMatched++;
                } else {
                    lavaFlowingExpected++;
                    if (exact) lavaFlowingMatched++;
                }
                if (!exact && actual.is(Blocks.OBSIDIAN)) lavaToObsidian++;
                if (!exact && actual.is(Blocks.COBBLESTONE)) lavaToCobblestone++;
                if (!exact && actual.is(Blocks.STONE)) lavaToStone++;
            }

            if (required.hasProperty(BlockStateProperties.WATERLOGGED)
                    && required.getValue(BlockStateProperties.WATERLOGGED)) {
                waterloggedExpected++;
                if (exact) waterloggedMatched++;
            }
        }

        return "water_source=" + waterSourceMatched + "/" + waterSourceExpected
                + " water_flowing=" + waterFlowingMatched + "/" + waterFlowingExpected
                + " waterlogged=" + waterloggedMatched + "/" + waterloggedExpected
                + " lava_source=" + lavaSourceMatched + "/" + lavaSourceExpected
                + " lava_flowing=" + lavaFlowingMatched + "/" + lavaFlowingExpected
                + " lava_to_obsidian=" + lavaToObsidian
                + " lava_to_cobblestone=" + lavaToCobblestone
                + " lava_to_stone=" + lavaToStone;
    }


    private static void fail(String reason) {
        terminal = true;
        Configs.Core.WORK_SWITCH.setBooleanValue(false);
        System.out.println("[BRUSH_MACHINE_CI] FAIL " + reason);
    }

    private record Target(BlockPos pos, BlockState required) {}
    private record Progress(int matchedTotal, int total) {}
    //#else
    //$$ public static void init() {
    //$$ }
    //#endif
}
