package me.aleksilassila.litematica.printer.handler.handlers;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import lombok.Getter;
import lombok.Setter;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.BlockMatchingType;
import me.aleksilassila.litematica.printer.enums.HighlightType;
import me.aleksilassila.litematica.printer.handler.Module;
import me.aleksilassila.litematica.printer.interfaces.Implementation;
import me.aleksilassila.litematica.printer.printer.*;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.action.ClickAction;
import me.aleksilassila.litematica.printer.printer.MissingMaterialTracker;
import me.aleksilassila.litematica.printer.utils.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
//#if MC >= 260300
//#endif
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public class Print extends Module {
    private static final boolean CI_DIAGNOSTICS = Boolean.getBoolean("litematica.printer.ciDiagnostics");
    private long diagNoSchematic;
    private long diagLavaGate;
    private long diagAir;
    private long diagSkip;
    private long diagNoAction;
    private long diagAllowed;
    private long diagNoValidSide;
    private long diagMissingItems;
    private final Map<String, Integer> diagNoSideByBlock = new TreeMap<>();
    private final Set<String> diagNoSideSamples = new LinkedHashSet<>();
    private long diagRemoteWait;
    private long diagLookWait;
    private long diagActionCalls;
    private long diagFluidBucketAttempts;
    private final Set<BlockPos> diagFluidBucketSamples = new LinkedHashSet<>();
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

    // Phase membership is diagnostic only. A failed target must not hold the
    // rest of the scan queue; the scheduler's stable priority ordering advances
    // from structural blocks to water and then lava.
    private final Set<BlockPos> structuralStageTargets = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> waterloggedStageTargets = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> waterSourceStageTargets = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> waterStageTargets = ConcurrentHashMap.newKeySet();
    private volatile PrinterBox waterStageIndexBox;
    private volatile WorldSchematic waterStageIndexSchematic;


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
        if (schematic == null) {
            if (CI_DIAGNOSTICS) diagNoSchematic++;
            return false;
        }

        BlockState required = schematic.getBlockState(blockPos);
        BlockState current = level.getBlockState(blockPos);

        // Fluid-only CI intentionally leaves the two machine controls untouched.
        if (Boolean.getBoolean("litematica.printer.fluidOnlyCiTest")
                && (required.is(Blocks.LEVER) || required.is(Blocks.TNT))) {
            return false;
        }


        // 如果原理图为空气且不破坏多余方块，则无法处理
        if (required.isAir()) {
            if (!Configs.Print.BREAK_EXTRA_BLOCK.getBooleanValue()) {
                if (CI_DIAGNOSTICS) diagAir++;
                return false;
            }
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
            if (lastSkipResult) {
                if (CI_DIAGNOSTICS) diagSkip++;
                return false;
            }
        }

        Action action = guide.getAction(ctx);
        if (action == null) {
            if (CI_DIAGNOSTICS) diagNoAction++;
            // Flowing fluids and temporarily unplaceable targets have no direct
            // click action. Back off so one such position cannot consume every
            // per-tick execution slot while later candidates wait in the queue.
            setCooldown(blockPos, Math.max(1, ConfigUtils.getPlaceCooldown()));
            return false;
        }
        this.action = action;
        if (CI_DIAGNOSTICS) diagAllowed++;
        return true;
    }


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

        // Deliberately skipped targets must not consume execution slots ahead
        // of real construction work. Keep them at the end of the queue.
        if (isExcludedFromConstructionStages(required)) return 99;

        if (required.getBlock() instanceof LiquidBlock) {
            var fluid = required.getFluidState();
            if (fluid.getType() == Fluids.WATER) {
                registerWaterStageTarget(pos);
                if (fluid.isSource()) {
                    registerWaterSourceStageTarget(pos);
                    return 2;
                }
                return 4; // Let Minecraft's fluid simulation produce flowing states.
            }
            if (fluid.getType() == Fluids.LAVA) return fluid.isSource() ? 5 : 6;
            return 6;
        }

        boolean waterlogged = BlockUtils.isWaterlogged(required);
        boolean waterEnvironment = waterlogged || BlockUtils.needsWater(required) || BlockUtils.isLiveCoral(required);
        if (waterEnvironment) {
            boolean skippedByWaterConfig = Configs.Print.SKIP_WATERLOGGED_BLOCK.getBooleanValue()
                    && (BlockUtils.needsWater(required) || BlockUtils.isLiveCoral(required));
            if (skippedByWaterConfig) return 99;

            registerWaterStageTarget(pos);
            if (waterlogged) {
                registerStructuralStageTarget(pos);
                registerWaterloggedStageTarget(pos);

                // First visit: place the block dry after ordinary structure.
                // Later visit: once that same block exists dry, move its bucket
                // interaction to the absolute final phase, after all fluids.
                BlockState current = level.getBlockState(pos);
                boolean dryBlockPlaced = current.getBlock() == required.getBlock()
                        && current.hasProperty(BlockStateProperties.WATERLOGGED)
                        && !current.getValue(BlockStateProperties.WATERLOGGED);
                return dryBlockPlaced ? 8 : 1;
            }
            // Aquatic blocks that require a water environment are placed after
            // source water has been installed.
            return 3;
        }

        registerStructuralStageTarget(pos);
        return 0;
    }

    private boolean isExcludedFromConstructionStages(BlockState required) {
        if (required.isAir()) return true;
        if (Boolean.getBoolean("litematica.printer.fluidOnlyCiTest")
                && (required.is(Blocks.LEVER) || required.is(Blocks.TNT))) {
            return true;
        }
        if (!Configs.Print.PRINT_SKIP.getBooleanValue()) return false;
        for (String pattern : Configs.Print.PRINT_SKIP_LIST.getStrings()) {
            if (MatchUtils.matches(pattern, required)) return true;
        }
        return false;
    }

    private void registerStructuralStageTarget(BlockPos pos) {
        structuralStageTargets.add(pos.immutable());
    }

    private void registerWaterloggedStageTarget(BlockPos pos) {
        waterloggedStageTargets.add(pos.immutable());
    }

    private void registerWaterSourceStageTarget(BlockPos pos) {
        waterSourceStageTargets.add(pos.immutable());
    }

    private void registerWaterStageTarget(BlockPos pos) {
        waterStageTargets.add(pos.immutable());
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
            structuralStageTargets.clear();
            waterloggedStageTargets.clear();
            waterSourceStageTargets.clear();
            waterStageTargets.clear();
        }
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
        boolean fluidBucketAction = reqItems != null && reqItems.length > 0
                && (reqItems[0] == Items.WATER_BUCKET || reqItems[0] == Items.LAVA_BUCKET);
        BlockState fluidActionBefore = fluidBucketAction ? level.getBlockState(blockPos) : null;
        // 检查是否有待交换的物品
        if (RemoteContainerUtils.hasPendingExchange()) {
            if (CI_DIAGNOSTICS) diagRemoteWait++;
            enterWaiting(blockPos);
            skipIteration.set(true);
            return;
        }
        Direction side = action.getValidSide(level, blockPos);
        if (side == null) {
            if (CI_DIAGNOSTICS) {
                diagNoValidSide++;
                recordNoSideDiagnostic(blockPos, action);
            }
            // No support face is available yet. Retry later, but let other
            // positions consume this tick's execution budget first.
            setCooldown(blockPos, Math.max(1, ConfigUtils.getPlaceCooldown()));
            addHighlight(blockPos, HighlightType.FAILED);
            return;
        }
        if (!InventoryUtils.switchToItems(player, reqItems)) {
            if (CI_DIAGNOSTICS) diagMissingItems++;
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
        // Precision-placement protocols compute a hit vector for placing the
        // schematic block. ClickAction instead interacts with an already placed
        // block (for example, emptying a water bucket into a dry waterloggable
        // block), so applying that placement vector can aim at the wrong location.
        if (!(action instanceof ClickAction)) {
            Vec3 hitModifier = LitematicaUtils.usePrecisionPlacement(blockPos, ctx.requiredState);
            if (hitModifier != null) {
                ActionManager.INSTANCE.hitModifier = hitModifier;
                ActionManager.INSTANCE.useProtocol = true;
            }
        }
        ActionManager.INSTANCE.setLook(action.getPlayerLook());
        ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(action.getNeedWaitModifyLook());
        boolean needWait = ActionManager.INSTANCE.sendQueue(player).needWaitModifyLook;
        if (CI_DIAGNOSTICS) {
            if (needWait) diagLookWait++;
            else diagActionCalls++;
            if (fluidBucketAction) {
                diagFluidBucketAttempts++;
                if (diagFluidBucketSamples.size() < 40 && diagFluidBucketSamples.add(blockPos.immutable())) {
                    System.out.println("[PRINTER_FLUID_ACTION] pos=" + blockPos
                            + " item=" + reqItems[0]
                            + " action=" + action.getClass().getSimpleName()
                            + " dispatch=" + ActionManager.INSTANCE.lastDispatchStatus
                            + " result=" + ActionManager.INSTANCE.lastInteractionResult
                            + " hitTarget=" + ActionManager.INSTANCE.lastDispatchedTarget
                            + " hitSide=" + ActionManager.INSTANCE.lastDispatchedSide
                            + " clientHand=" + player.getMainHandItem()
                            + " selectedSlot=" + InventoryUtils.getSelectedSlot(player.getInventory())
                            + " before=" + fluidActionBefore
                            + " after=" + level.getBlockState(blockPos));
                }
            }
        }
        if (needWait) {
            skipIteration.set(true);
        }
        setCooldown(blockPos, ConfigUtils.getPlaceCooldown());
        if (reqItems != null)
            addHighlight(blockPos, HighlightType.PLACE);
        else
            addHighlight(blockPos, HighlightType.ADJUST);
    }

    private void recordNoSideDiagnostic(BlockPos pos, Action action) {
        String requiredId = BlockUtils.getKeyString(ctx.requiredState.getBlock());
        diagNoSideByBlock.merge(requiredId, 1, Integer::sum);
        if (diagNoSideSamples.size() >= 12) return;

        StringBuilder neighbors = new StringBuilder();
        int clickableSolid = 0;
        int candidateFaces = 0;
        int candidateFacesWithSupport = 0;
        for (Direction direction : Direction.values()) {
            boolean candidateFace = action.getSides().containsKey(direction);
            if (candidateFace) candidateFaces++;
            BlockPos neighborPos = pos.relative(direction);
            BlockState neighbor = level.getBlockState(neighborPos);
            boolean clickable = BlockUtils.canBeClicked(level, neighborPos);
            boolean replaceable = BlockUtils.isReplaceable(neighbor);
            boolean supportedFace = candidateFace && clickable && !replaceable;
            if (clickable && !replaceable) clickableSolid++;
            if (supportedFace) candidateFacesWithSupport++;
            if (neighbors.length() > 0) neighbors.append(',');
            neighbors.append(direction.name()).append('=')
                    .append(BlockUtils.getKeyString(neighbor.getBlock()))
                    .append("{candidate=").append(candidateFace)
                    .append(",shape=").append(clickable)
                    .append(",replaceable=").append(replaceable)
                    .append('}');
        }

        diagNoSideSamples.add("pos=" + pos
                + " required=" + ctx.requiredState
                + " current=" + ctx.currentState
                + " candidateSides=" + action.getSides().keySet()
                + " candidateFaces=" + candidateFaces
                + " candidateFacesWithSupport=" + candidateFacesWithSupport
                + " clickableSolidNeighbors=" + clickableSolid
                + " canSurvive=" + ctx.requiredState.canSurvive(level, pos)
                + " neighbors=[" + neighbors + "]");
    }

    @Override
    protected String getDiagnosticDetails() {
        if (!CI_DIAGNOSTICS) return "";
        return "print{allowed=" + diagAllowed
                + ",noAction=" + diagNoAction
                + ",lavaGate=" + diagLavaGate
                + ",skip=" + diagSkip
                + ",air=" + diagAir
                + ",noSide=" + diagNoValidSide
                + ",noSideByBlock=" + diagNoSideByBlock
                + ",noSideSamples=" + diagNoSideSamples
                + ",missingItems=" + diagMissingItems
                + ",remoteWait=" + diagRemoteWait
                + ",lookWait=" + diagLookWait
                + ",actionCalls=" + diagActionCalls
                + ",fluidBucketAttempts=" + diagFluidBucketAttempts
                + ",fluidBucketSamples=" + diagFluidBucketSamples
                + ",structuralTargets=" + structuralStageTargets.size()
                + ",waterloggedTargets=" + waterloggedStageTargets.size()
                + ",waterSources=" + waterSourceStageTargets.size()
                + ",waterTargets=" + waterStageTargets.size()
                + "}";
    }

    @Override
    public void resetScanState() {
        super.resetScanState();
        clearWaterWait();
        structuralStageTargets.clear();
        waterloggedStageTargets.clear();
        waterSourceStageTargets.clear();
        waterStageTargets.clear();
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