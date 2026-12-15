package me.aleksilassila.litematica.printer.handler.handlers;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
//#if MC >= 260300
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.selection.Box;
//#endif
import fi.dy.masa.litematica.world.WorldSchematic;
import lombok.Getter;
import lombok.Setter;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.BlockMatchingType;
import me.aleksilassila.litematica.printer.enums.HighlightType;
import me.aleksilassila.litematica.printer.handler.Module;
import me.aleksilassila.litematica.printer.handler.ModuleManager;
import me.aleksilassila.litematica.printer.interfaces.Implementation;
import me.aleksilassila.litematica.printer.search.SearchScheduler;
import me.aleksilassila.litematica.printer.printer.*;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.action.ClickAction;
import me.aleksilassila.litematica.printer.printer.MissingMaterialTracker;
import me.aleksilassila.litematica.printer.utils.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
//#if MC >= 260300
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
//#endif
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public class Print extends Module {
    public final static String NAME = "print";

    private final PlacementGuide guide;

    @Getter
    @Setter
    private boolean pistonNeedFix;

    @Getter
    @Setter
    private boolean printerMemorySync;

    private Action action;

    private SchematicBlockContext ctx;

    // canProcessPos 缓存
    private List<String> lastSkipConfig = Collections.emptyList();
    private Set<String> skipSet = Collections.emptySet();
    private BlockState lastSkipState = null;
    private boolean lastSkipResult = false;

    // 等待水产生队列
    @Getter @Setter
    private BlockPos watingForWaterPos;

    // 等待水生成的最大tick数：超过仍未出水则警告并关闭打印机
    private static final int MAX_WAIT_WATER_TICKS = 60;
    // 等待水ack/冰块放置ack的宽限tick数：期间即使无冰无水也不清除标记，避免重放冰破坏刚生成的水源
    private static final int WAIT_ACK_GRACE_TICKS = 10;
    private int watingForWaterTicks;

    // Index of water-related schematic targets found by the completed background scan.
    // It persists across rounds so lava cannot overtake an unresolved water position.
    private final Set<BlockPos> waterStageTargets = ConcurrentHashMap.newKeySet();
    private volatile PrinterBox waterStageIndexBox;
    private volatile WorldSchematic waterStageIndexSchematic;
    private volatile long waterStageReadinessTick = Long.MIN_VALUE;
    private volatile boolean waterStageReady;

    //#if MC >= 260300
    private long leverConstructionCacheTick = Long.MIN_VALUE;
    private final Map<LeverConstructionCacheKey, Boolean> leverConstructionCache = new HashMap<>();
    private record LeverConstructionCacheKey(BlockPos pos, boolean activating) {}

    // TNT is the final placement stage: if the redstone circuit is already armed,
    // vanilla may prime TNT from the placement/neighbor update immediately.
    private long tntConstructionCacheTick = Long.MIN_VALUE;
    private final Map<BlockPos, Boolean> tntConstructionCache = new HashMap<>();
    //#endif

    public Print() {
        super(NAME, Configs.Print.ENABLED, Configs.Print.PRINT_SELECTION_TYPE, true);
        this.guide = new PlacementGuide(client);
        this.needSchematic = true;
    }

    @Override
    protected int getTickInterval() {
        return Configs.Placement.PLACE_INTERVAL.getIntegerValue();
    }

    @Override
    protected int getMaxExecutions() {
        return Configs.Placement.PLACE_BLOCKS_PER_TICK.getIntegerValue();
    }

    @Override
    public boolean canProcessPos(BlockPos blockPos) {
        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) return false;

        BlockState required = schematic.getBlockState(blockPos);
        BlockState current = level.getBlockState(blockPos);

        //#if MC >= 260300
        // A powered schematic lever is both a placement candidate and a redstone
        // command. Keep it out of the execution path until the complete transformed
        // placement (not merely the current player-range scan) is built.
        if (required.is(Blocks.LEVER)
                && required.hasProperty(BlockStateProperties.POWERED)
                && required.getValue(BlockStateProperties.POWERED)
                && !isLeverConstructionReady(blockPos, current)) {
            return false;
        }

        // TNT must not enter a live redstone circuit until its support, the fluid
        // chamber, the piston/observer assembly and storage are already present.
        // The full transformed placement is checked, not the player's range box.
        if (required.is(Blocks.TNT) && !isTntConstructionReady(blockPos)) {
            return false;
        }
        //#endif

        // Lava is the final construction phase. Keep it blocked until every
        // waterlogged/water-environment/source/flow target seen in the scan
        // has reached its exact schematic state in the live world.
        if (required.getBlock() instanceof LiquidBlock
                && required.getFluidState().getType() == Fluids.LAVA
                && (SearchScheduler.INSTANCE.isBusy() || !areWaterStageTargetsReady())) {
            // The previous round may still have queued lava while a new scan is
            // discovering additional water targets. Wait for the complete scan.
            return false;
        }

        // 如果原理图为空气且不破坏多余方块，则无法处理
        if (required.isAir()) {
            if (!Configs.Print.BREAK_EXTRA_BLOCK.getBooleanValue()) return false;
        }

        this.ctx = new SchematicBlockContext(client, level, schematic, blockPos, current, required);

        if (Configs.Print.PRINT_SKIP.getBooleanValue()) {
            List<String> currentConfig = Configs.Print.PRINT_SKIP_LIST.getStrings();
            if (!currentConfig.equals(lastSkipConfig)) {
                skipSet = new HashSet<>(currentConfig);
                lastSkipConfig = currentConfig;
                lastSkipState = null;
            }

            BlockState requiredState = ctx.requiredState;
            if (!requiredState.equals(lastSkipState)) {
                lastSkipState = requiredState;
                lastSkipResult = false;
                for (String s : skipSet) {
                    if (MatchUtils.matches(s, ctx.requiredState)) {
                        lastSkipResult = true;
                        break;
                    }
                }
            }
            if (lastSkipResult) return false;
        }

        Action action = guide.getAction(ctx);
        if (action == null) return false;
        this.action = action;
        return true;
    }

    //#if MC >= 260300
    private boolean isTntConstructionReady(BlockPos tntPos) {
        if (level == null) return false;

        long tick = level.getGameTime();
        if (tick != tntConstructionCacheTick) {
            tntConstructionCache.clear();
            tntConstructionCacheTick = tick;
        }
        Boolean cached = tntConstructionCache.get(tntPos);
        if (cached != null) return cached;

        boolean foundContainingPlacement = false;
        boolean ready = true;

        for (SchematicPlacement placement : DataManager.getSchematicPlacementManager()
                .getAllSchematicsPlacements()) {
            if (!placement.isEnabled()) continue;

            var regionBoxes = placement.getSubRegionBoxes(
                    SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED);
            boolean containsTnt = false;
            for (Box regionBox : regionBoxes.values()) {
                BlockPos first = regionBox.getPos1();
                BlockPos second = regionBox.getPos2();
                if (contains(regionBox, tntPos)) {
                    containsTnt = true;
                    break;
                }
            }
            if (!containsTnt) continue;

            foundContainingPlacement = true;
            for (Box regionBox : regionBoxes.values()) {
                BlockPos first = regionBox.getPos1();
                BlockPos second = regionBox.getPos2();
                int minX = Math.min(first.getX(), second.getX());
                int minY = Math.min(first.getY(), second.getY());
                int minZ = Math.min(first.getZ(), second.getZ());
                int maxX = Math.max(first.getX(), second.getX());
                int maxY = Math.max(first.getY(), second.getY());
                int maxZ = Math.max(first.getZ(), second.getZ());

                for (int y = minY; y <= maxY && ready; y++) {
                    for (int z = minZ; z <= maxZ && ready; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            BlockPos targetPos = new BlockPos(x, y, z);
                            BlockState required = LitematicaUtils.getBlockState(targetPos);

                            if (required.isAir()
                                    && !Configs.Print.BREAK_EXTRA_BLOCK.getBooleanValue()) {
                                continue;
                            }
                            if (required.is(Blocks.TNT)) continue;

                            BlockState actual = level.getBlockState(targetPos);
                            if (!matchesTntPrerequisiteState(required, actual)) {
                                ready = false;
                                break;
                            }
                        }
                    }
                }
                if (!ready) break;
            }
            if (!ready) break;
        }

        ready &= foundContainingPlacement;
        tntConstructionCache.put(tntPos.immutable(), ready);
        return ready;
    }

    private static boolean contains(Box box, BlockPos pos) {
        BlockPos first = box.getPos1();
        BlockPos second = box.getPos2();
        return pos.getX() >= Math.min(first.getX(), second.getX())
                && pos.getX() <= Math.max(first.getX(), second.getX())
                && pos.getY() >= Math.min(first.getY(), second.getY())
                && pos.getY() <= Math.max(first.getY(), second.getY())
                && pos.getZ() >= Math.min(first.getZ(), second.getZ())
                && pos.getZ() <= Math.max(first.getZ(), second.getZ());
    }

    private static boolean matchesTntPrerequisiteState(BlockState required, BlockState actual) {
        if (required.getBlock() != actual.getBlock()) return false;

        // Redstone power is expected to change as the finished machine arms.
        // Keep geometry/orientation/waterlogging/fluid-level exact, but ignore
        // transient signal properties so an intentionally powered circuit does
        // not deadlock its final TNT placement.
        for (Property<?> property : required.getProperties()) {
            String name = property.getName();
            if (name.equals("power") || name.equals("powered") || name.equals("lit")
                    || name.equals("extended") || name.equals("locked") || name.equals("enabled")) {
                continue;
            }
            if (!actual.hasProperty(property)
                    || !Objects.equals(required.getValue(property), actual.getValue(property))) {
                return false;
            }
        }
        return true;
    }

    private boolean isLeverConstructionReady(BlockPos leverPos, BlockState currentState) {
        if (level == null) return false;

        boolean activating = currentState.is(Blocks.LEVER);
        long tick = level.getGameTime();
        if (tick != leverConstructionCacheTick) {
            leverConstructionCache.clear();
            leverConstructionCacheTick = tick;
        }

        LeverConstructionCacheKey key = new LeverConstructionCacheKey(leverPos.immutable(), activating);
        Boolean cached = leverConstructionCache.get(key);
        if (cached != null) return cached;

        boolean foundContainingPlacement = false;
        boolean ready = true;

        for (SchematicPlacement placement : DataManager.getSchematicPlacementManager()
                .getAllSchematicsPlacements()) {
            if (!placement.isEnabled()) continue;

            var regionBoxes = placement.getSubRegionBoxes(
                    SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED);
            boolean containsLever = false;
            for (Box regionBox : regionBoxes.values()) {
                BlockPos first = regionBox.getPos1();
                BlockPos second = regionBox.getPos2();
                if (leverPos.getX() >= Math.min(first.getX(), second.getX())
                        && leverPos.getX() <= Math.max(first.getX(), second.getX())
                        && leverPos.getY() >= Math.min(first.getY(), second.getY())
                        && leverPos.getY() <= Math.max(first.getY(), second.getY())
                        && leverPos.getZ() >= Math.min(first.getZ(), second.getZ())
                        && leverPos.getZ() <= Math.max(first.getZ(), second.getZ())) {
                    containsLever = true;
                    break;
                }
            }
            if (!containsLever) continue;

            foundContainingPlacement = true;
            for (Box regionBox : regionBoxes.values()) {
                BlockPos first = regionBox.getPos1();
                BlockPos second = regionBox.getPos2();
                int minX = Math.min(first.getX(), second.getX());
                int minY = Math.min(first.getY(), second.getY());
                int minZ = Math.min(first.getZ(), second.getZ());
                int maxX = Math.max(first.getX(), second.getX());
                int maxY = Math.max(first.getY(), second.getY());
                int maxZ = Math.max(first.getZ(), second.getZ());

                for (int y = minY; y <= maxY && ready; y++) {
                    for (int z = minZ; z <= maxZ && ready; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            BlockPos targetPos = new BlockPos(x, y, z);
                            if (targetPos.equals(leverPos)) continue;

                            BlockState required = LitematicaUtils.getBlockState(targetPos);
                            if (required.isAir() && !Configs.Print.BREAK_EXTRA_BLOCK.getBooleanValue()) {
                                continue;
                            }

                            BlockState actual = level.getBlockState(targetPos);
                            if (required.is(Blocks.LEVER)
                                    && required.hasProperty(BlockStateProperties.POWERED)
                                    && required.getValue(BlockStateProperties.POWERED)) {
                                // Other powered levers may be placed OFF during the
                                // construction phase, but all must exist before the
                                // first one is allowed to turn ON.
                                if (!activating) continue;
                                if (BlockMatchingType.get(required, actual,
                                        BlockStateProperties.POWERED) != BlockMatchingType.CORRECT) {
                                    ready = false;
                                    break;
                                }
                            } else if (BlockMatchingType.get(required, actual)
                                    != BlockMatchingType.CORRECT) {
                                ready = false;
                                break;
                            }
                        }
                    }
                }
                if (!ready) break;
            }
            if (!ready) break;
        }

        ready &= foundContainingPlacement;
        leverConstructionCache.put(key, ready);
        return ready;
    }
    //#endif

    @Override
    public boolean isCorrectBlock(BlockPos pos) {
        BlockState required = LitematicaUtils.getBlockState(pos);
        BlockState current = level.getBlockState(pos);
        return BlockMatchingType.get(required, current) == BlockMatchingType.CORRECT;
    }

    @Override
    public int getCandidatePriority(BlockPos pos) {
        ensureWaterStageIndexScope();
        BlockState required = LitematicaUtils.getBlockState(pos);
        if (required.getBlock() instanceof LiquidBlock) {
            var fluid = required.getFluidState();
            if (fluid.getType() == Fluids.WATER) {
                registerWaterStageTarget(pos);
                return fluid.isSource() ? 2 : 3;
            }
            if (fluid.getType() == Fluids.LAVA) return fluid.isSource() ? 4 : 5;
            return 5;
        }
        // Redstone controls must be the final construction stage. In particular,
        // a powered lever in a schematic must not activate a machine while its
        // pistons, observers, fluids, or supporting blocks are still being built.
        // Placement first creates the lever in its default unpowered state; the
        // normal ClickAction then changes POWERED only after all earlier stages.
        if (required.is(Blocks.LEVER)) return 6;
        if (required.is(Blocks.TNT)) return 7;

        // Waterlogged blocks and blocks that require a water environment are
        // indexed separately: a waterlogged block contains source water itself,
        // and its neighbor-update behavior may propagate that water.
        boolean waterEnvironment = BlockUtils.isWaterlogged(required) || BlockUtils.needsWater(required);
        if (waterEnvironment) {
            // Match PlacementGuide's actual skip rule exactly. Otherwise skipped
            // seagrass/coral/waterlogged targets remain permanently incomplete
            // and can hold the final lava phase closed forever.
            boolean skippedByWaterConfig = Configs.Print.SKIP_WATERLOGGED_BLOCK.getBooleanValue()
                    && (BlockUtils.needsWater(required) || BlockUtils.isLiveCoral(required));
            if (!skippedByWaterConfig) {
                registerWaterStageTarget(pos);
            }
            return 1;
        }
        return 0;
    }

    private void registerWaterStageTarget(BlockPos pos) {
        if (waterStageTargets.add(pos.immutable())) {
            // A new target may arrive while the previous readiness result is cached
            // for this tick. Invalidate it immediately so lava cannot pass early.
            waterStageReadinessTick = Long.MIN_VALUE;
        }
    }

    private void ensureWaterStageIndexScope() {
        PrinterBox currentBox = box == null ? null : box.get();
        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (currentBox == null || schematic == null) return;
        if (currentBox.equals(waterStageIndexBox) && schematic == waterStageIndexSchematic) return;

        synchronized (this) {
            if (currentBox.equals(waterStageIndexBox) && schematic == waterStageIndexSchematic) return;
            waterStageIndexBox = currentBox;
            waterStageIndexSchematic = schematic;
            waterStageTargets.clear();
            waterStageReadinessTick = Long.MIN_VALUE;
            waterStageReady = false;
        }
    }

    private boolean areWaterStageTargetsReady() {
        ensureWaterStageIndexScope();
        long tick = ModuleManager.getCurrentHandlerTime();
        if (waterStageReadinessTick == tick) return waterStageReady;

        boolean ready = true;
        for (BlockPos target : waterStageTargets) {
            BlockState required = LitematicaUtils.getBlockState(target);
            if (!required.equals(level.getBlockState(target))) {
                ready = false;
                break;
            }
        }

        waterStageReady = ready;
        waterStageReadinessTick = tick;
        return ready;
    }


    @Override
    @Nullable
    protected Item[] getRequiredItems(BlockPos pos) {
        // canProcessPos 已设置 this.action 和 this.ctx
        if (this.action != null && this.ctx != null) {
            return this.action.getRequiredItems(this.ctx.requiredState.getBlock());
        }
        return null;
    }

    @Override
    protected void executeIteration(BlockPos blockPos, AtomicReference<Boolean> skipIteration) {
        boolean placingIceForWater = false;
        if (Configs.Print.PRINT_ICE_FOR_WATER.getBooleanValue()
                && !(ctx.requiredState.getBlock() instanceof LiquidBlock)
                && BlockUtils.needsWater(ctx.requiredState)) {
            boolean isWaitingHere = watingForWaterPos != null && watingForWaterPos.equals(blockPos);
            boolean isIce = ctx.currentState.getBlock() instanceof IceBlock;
            boolean waterReady = BlockUtils.isWaterSource(ctx.currentState) || BlockUtils.isWaterlogged(ctx.currentState);
            // 等待标记过期：连续 WAIT_ACK_GRACE_TICKS 个等待tick内无冰无水且无待挖掘任务（如水被玩家/活塞移除）
            // 才清除标记。宽限期覆盖冰块放置/破坏后的 ack 往返，避免重放冰破坏刚生成的水源。
            if (isWaitingHere && !isIce && !waterReady && !BreakUtils.INSTANCE.inQueue(blockPos)
                    && watingForWaterTicks >= WAIT_ACK_GRACE_TICKS) {
                clearWaterWait();
                isWaitingHere = false;
            }
            switch (IceForWaterFlow.decide(isWaitingHere, isIce, waterReady, watingForWaterTicks, MAX_WAIT_WATER_TICKS)) {
                case PLACE_BLOCK -> {
                    // 水已生成：走下方正常放置流程，放置含水方块（buildAction 已返回对应 Action）
                    if (isWaitingHere) clearWaterWait();
                }
                case KEEP_WAITING -> {
                    if (isIce) ensureIceBreakQueued(blockPos);
                    watingForWaterTicks++;
                    enterWaiting(blockPos);
                    skipIteration.set(true);
                    return;
                }
                case WAIT_TIMEOUT -> {
                    // 等待 MAX_WAIT_WATER_TICKS tick 仍无水生成：警告并关闭打印机
                    clearWaterWait();
                    MessageUtils.setOverlayMessage(I18n.ICE_WATER_TIMEOUT.getName());
                    Configs.Core.WORK_SWITCH.setBooleanValue(false);
                    return;
                }
                case BREAK_ICE_AND_WAIT -> {
                    queueIceBreakAndWait(blockPos);
                    skipIteration.set(true);
                    return;
                }
                case PLACE_ICE -> placingIceForWater = true; // 走下方正常放置流程放冰
            }
        }
        // 下落检查
        if (Configs.Placement.FALLING_CHECK.getBooleanValue()
                && ctx.requiredState.getBlock() instanceof FallingBlock) {
            BlockPos downPos = blockPos.below();

            if (FallingBlock.isFree(level.getBlockState(downPos))) {
                MessageUtils.setOverlayMessage(
                        I18n.BLOCK_NO_SUPPORT.getName(ctx.getRequiredBlockName().getString()));
                addHighlight(blockPos, HighlightType.FAILED);
                return;
            } else if (level.getBlockState(downPos) != ctx.schematic.getBlockState(downPos)) {
                MessageUtils.setOverlayMessage(
                        I18n.BLOCK_MISMATCH.getName(ctx.getRequiredBlockName().getString()));
                addHighlight(blockPos, HighlightType.FAILED);
                return;
            }
        }
        Item[] reqItems = action.getRequiredItems(ctx.requiredState.getBlock());
        // 检查是否有待交换的物品
        if (RemoteContainerUtils.hasPendingExchange()) {
            enterWaiting(blockPos);
            skipIteration.set(true);
            return;
        }
        Direction side = action.getValidSide(level, blockPos);
        if (side == null) {
            addHighlight(blockPos, HighlightType.FAILED);
            return;
        }
        if (!InventoryUtils.switchToItems(player, reqItems)) {
            if (QuickShulkerUtils.isOpenHandler()) {
                enterWaiting(blockPos);
                skipIteration.set(true);
                return;
            }
            setCooldown(blockPos, ConfigUtils.getPlaceCooldown());
            recordMissingMaterial(reqItems);
            if (reqItems != null && reqItems.length > 0 && reqItems[0] != null
                    && !QuickShulkerUtils.isOpenHandler()
                    && Configs.Print.USE_REMOTE_CONTAINER.getBooleanValue()) {
                RemoteContainerUtils.tryGetItemFromContainers(reqItems[0]);
            }
            addHighlight(blockPos, HighlightType.FAILED);
            return;
        }
        boolean useShift;
        if (action.getShift() == null) {
            useShift =
                    (Implementation.isInteractive(
                                            level.getBlockState(blockPos.relative(side)).getBlock())
                                    && !(action instanceof ClickAction))
                            || Configs.Print.PRINT_FORCED_SNEAK.getBooleanValue();
        } else {
            useShift = action.getShift();
        }
        action.queueAction(blockPos, side, useShift, player);
        // 放冰完成：入队挖掘并进入等待水生成
        if (placingIceForWater) {
            ActionManager.INSTANCE.setLook(action.getPlayerLook());
            ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(action.getNeedWaitModifyLook());
            ActionManager.INSTANCE.sendQueue(player);
            queueIceBreakAndWait(blockPos);
            skipIteration.set(true);
            return;
        }
        Vec3 hitModifier = LitematicaUtils.usePrecisionPlacement(blockPos, ctx.requiredState);
        if (hitModifier != null) {
            ActionManager.INSTANCE.hitModifier = hitModifier;
            ActionManager.INSTANCE.useProtocol = true;
        }
        ActionManager.INSTANCE.setLook(action.getPlayerLook());
        ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(action.getNeedWaitModifyLook());
        boolean needWait = ActionManager.INSTANCE.sendQueue(player).needWaitModifyLook;
        if (needWait) {
            skipIteration.set(true);
        }
        setCooldown(blockPos, ConfigUtils.getPlaceCooldown());
        if (reqItems != null)
            addHighlight(blockPos, HighlightType.PLACE);
        else
            addHighlight(blockPos, HighlightType.ADJUST);
    }

    @Override
    public void resetScanState() {
        super.resetScanState();
        clearWaterWait();
        waterStageTargets.clear();
        waterStageReadinessTick = Long.MIN_VALUE;
        waterStageReady = false;
    }

    private void queueIceBreakAndWait(BlockPos pos) {
        ensureIceBreakQueued(pos);
        watingForWaterPos = pos.immutable();
        watingForWaterTicks = 0;
        enterWaiting(pos);
    }

    private void clearWaterWait() {
        watingForWaterPos = null;
        watingForWaterTicks = 0;
    }

    private void ensureIceBreakQueued(BlockPos pos) {
        if (!BreakUtils.INSTANCE.inQueue(pos) && !BreakUtils.INSTANCE.isBreaking(pos)) {
            BreakUtils.INSTANCE.add(pos);
        }
    }

    private void recordMissingMaterial(Item[] reqItems) {
        if (reqItems != null && reqItems.length > 0 && reqItems[0] != null) {
            MissingMaterialTracker.getInstance()
                    .recordMissing(reqItems[0], ctx.getRequiredBlockName());
        }
    }
}