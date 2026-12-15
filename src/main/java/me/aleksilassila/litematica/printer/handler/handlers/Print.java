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

    // Explicit construction phases:
    // 1) all structural blocks (waterlogged blocks may be dry during this phase),
    // 2) waterlogged blocks and source water,
    // 3) flowing water / water-dependent blocks, then
    // 4) lava after every water target matches exactly.
    private final Set<BlockPos> structuralStageTargets = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> waterloggedStageTargets = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> waterSourceStageTargets = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> waterStageTargets = ConcurrentHashMap.newKeySet();
    private volatile PrinterBox waterStageIndexBox;
    private volatile WorldSchematic waterStageIndexSchematic;
    private volatile long structuralStageReadinessTick = Long.MIN_VALUE;
    private volatile boolean structuralStageReady;
    private volatile long waterloggedStageReadinessTick = Long.MIN_VALUE;
    private volatile boolean waterloggedStageReady;
    private volatile long waterSourceStageReadinessTick = Long.MIN_VALUE;
    private volatile boolean waterSourceStageReady;
    private volatile long waterStageReadinessTick = Long.MIN_VALUE;
    private volatile boolean waterStageReady;
    private long diagStructuralGate;
    private long diagWaterloggedGate;
    private long diagWaterSourceGate;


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


        boolean waterloggedTarget = BlockUtils.isWaterlogged(required)
                && !Configs.Print.SKIP_WATERLOGGED_BLOCK.getBooleanValue();
        boolean waterDependentTarget = !(required.getBlock() instanceof LiquidBlock)
                && BlockUtils.needsWater(required)
                && !Configs.Print.SKIP_WATERLOGGED_BLOCK.getBooleanValue();

        // Phase 1 barrier: waterlogged blocks are first placed dry, but their
        // bucket interaction is withheld until every structural target discovered
        // in the current scan has reached its required non-fluid block state.
        if (waterloggedTarget
                && current.getBlock() == required.getBlock()
                && current.hasProperty(BlockStateProperties.WATERLOGGED)
                && !current.getValue(BlockStateProperties.WATERLOGGED)
                && (SearchScheduler.INSTANCE.isBusy() || !areStructuralStageTargetsReady())) {
            if (CI_DIAGNOSTICS) diagStructuralGate++;
            return false;
        }

        // Phase 2: only begin installing source water after all structural blocks
        // and all waterlogged block interactions have completed.
        if (required.getBlock() instanceof LiquidBlock
                && required.getFluidState().getType() == Fluids.WATER
                && (SearchScheduler.INSTANCE.isBusy()
                    || !areStructuralStageTargetsReady()
                    || !areWaterloggedStageTargetsReady())) {
            if (CI_DIAGNOSTICS) diagWaterloggedGate++;
            return false;
        }

        // Water-dependent non-liquid blocks (for example seagrass) are placed
        // after source water exists. They remain part of the water stage for the
        // final exact-state barrier before lava.
        if (waterDependentTarget && !waterloggedTarget
                && (SearchScheduler.INSTANCE.isBusy()
                    || !areStructuralStageTargetsReady()
                    || !areWaterSourceStageTargetsReady())) {
            if (CI_DIAGNOSTICS) diagWaterSourceGate++;
            return false;
        }

        // Lava is the final construction phase. Keep it blocked until every
        // waterlogged/water-environment/source/flow target seen in the scan
        // has reached its exact schematic state in the live world.
        if (required.getBlock() instanceof LiquidBlock
                && required.getFluidState().getType() == Fluids.LAVA
                && (SearchScheduler.INSTANCE.isBusy()
                    || !areStructuralStageTargetsReady()
                    || !areWaterStageTargetsReady())) {
            if (CI_DIAGNOSTICS) diagLavaGate++;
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

        // Do not let deliberately skipped targets keep the structural barrier
        // closed forever. This includes the non-destructive fluid-only CI controls.
        if (isExcludedFromConstructionStages(required)) return 7;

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
            if (skippedByWaterConfig) return 7;

            registerWaterStageTarget(pos);
            if (waterlogged) {
                // The block itself belongs to structural phase 1 as a dry state,
                // then to waterlogged phase 2 for direct bucket filling.
                registerStructuralStageTarget(pos);
                registerWaterloggedStageTarget(pos);
                return 1;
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
        if (structuralStageTargets.add(pos.immutable())) {
            structuralStageReadinessTick = Long.MIN_VALUE;
        }
    }

    private void registerWaterloggedStageTarget(BlockPos pos) {
        if (waterloggedStageTargets.add(pos.immutable())) {
            waterloggedStageReadinessTick = Long.MIN_VALUE;
        }
    }

    private void registerWaterSourceStageTarget(BlockPos pos) {
        if (waterSourceStageTargets.add(pos.immutable())) {
            waterSourceStageReadinessTick = Long.MIN_VALUE;
        }
    }

    private void registerWaterStageTarget(BlockPos pos) {
        if (waterStageTargets.add(pos.immutable())) {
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
            structuralStageTargets.clear();
            waterloggedStageTargets.clear();
            waterSourceStageTargets.clear();
            waterStageTargets.clear();
            structuralStageReadinessTick = Long.MIN_VALUE;
            structuralStageReady = false;
            waterloggedStageReadinessTick = Long.MIN_VALUE;
            waterloggedStageReady = false;
            waterSourceStageReadinessTick = Long.MIN_VALUE;
            waterSourceStageReady = false;
            waterStageReadinessTick = Long.MIN_VALUE;
            waterStageReady = false;
        }
    }

    private boolean isStructuralStateReady(BlockState required, BlockState actual) {
        if (required.equals(actual)) return true;
        if (!BlockUtils.isWaterlogged(required)
                || actual.getBlock() != required.getBlock()
                || !actual.hasProperty(BlockStateProperties.WATERLOGGED)
                || actual.getValue(BlockStateProperties.WATERLOGGED)) {
            return false;
        }
        return required.setValue(BlockStateProperties.WATERLOGGED, false).equals(actual);
    }

    private boolean areStructuralStageTargetsReady() {
        ensureWaterStageIndexScope();
        long tick = ModuleManager.getCurrentHandlerTime();
        if (structuralStageReadinessTick == tick) return structuralStageReady;

        boolean ready = true;
        for (BlockPos target : structuralStageTargets) {
            BlockState required = LitematicaUtils.getBlockState(target);
            if (!isStructuralStateReady(required, level.getBlockState(target))) {
                ready = false;
                break;
            }
        }
        structuralStageReady = ready;
        structuralStageReadinessTick = tick;
        return ready;
    }

    private boolean areWaterloggedStageTargetsReady() {
        ensureWaterStageIndexScope();
        long tick = ModuleManager.getCurrentHandlerTime();
        if (waterloggedStageReadinessTick == tick) return waterloggedStageReady;

        boolean ready = true;
        for (BlockPos target : waterloggedStageTargets) {
            BlockState required = LitematicaUtils.getBlockState(target);
            if (!required.equals(level.getBlockState(target))) {
                ready = false;
                break;
            }
        }
        waterloggedStageReady = ready;
        waterloggedStageReadinessTick = tick;
        return ready;
    }

    private boolean areWaterSourceStageTargetsReady() {
        ensureWaterStageIndexScope();
        long tick = ModuleManager.getCurrentHandlerTime();
        if (waterSourceStageReadinessTick == tick) return waterSourceStageReady;

        boolean ready = true;
        for (BlockPos target : waterSourceStageTargets) {
            BlockState required = LitematicaUtils.getBlockState(target);
            if (!required.equals(level.getBlockState(target))) {
                ready = false;
                break;
            }
        }
        waterSourceStageReady = ready;
        waterSourceStageReadinessTick = tick;
        return ready;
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
                + ",structuralTargets=" + structuralStageTargets.size()
                + ",structuralReady=" + structuralStageReady
                + ",structuralGate=" + diagStructuralGate
                + ",waterloggedTargets=" + waterloggedStageTargets.size()
                + ",waterloggedReady=" + waterloggedStageReady
                + ",waterloggedGate=" + diagWaterloggedGate
                + ",waterSources=" + waterSourceStageTargets.size()
                + ",waterSourceReady=" + waterSourceStageReady
                + ",waterSourceGate=" + diagWaterSourceGate
                + ",waterTargets=" + waterStageTargets.size()
                + ",waterReady=" + waterStageReady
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
        structuralStageReadinessTick = Long.MIN_VALUE;
        structuralStageReady = false;
        waterloggedStageReadinessTick = Long.MIN_VALUE;
        waterloggedStageReady = false;
        waterSourceStageReadinessTick = Long.MIN_VALUE;
        waterSourceStageReady = false;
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