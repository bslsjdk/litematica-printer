package me.aleksilassila.litematica.printer.printer;

import lombok.Setter;
import me.aleksilassila.litematica.printer.Reference;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.mixin.extension.MultiPlayerGameModeExtension;
import me.aleksilassila.litematica.printer.utils.BlockUtils;
import me.aleksilassila.litematica.printer.utils.PacketUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.BucketItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.function.BooleanSupplier;

//#if MC > 12105
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.world.entity.player.Input;
//#else
//$$ import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
//#endif

public class ActionManager {
    public static final ActionManager INSTANCE = new ActionManager();

    public BlockPos target;
    public Direction side;
    public Vec3 hitModifier;
    public boolean useShift = false;
    public boolean useProtocol = false;
    @Setter
    @Nullable
    public PlayerLook look;
    public boolean needWaitModifyLook = false;

    // Last dispatch outcome is retained for printer diagnostics after clearQueue().
    @Nullable
    public InteractionResult lastInteractionResult;
    public String lastDispatchStatus = "NOT_SENT";
    @Nullable
    public BlockPos lastDispatchedTarget;
    @Nullable
    public Direction lastDispatchedSide;
    private boolean actionRequiresWaitModifyLook = false;
    @Nullable
    private BooleanSupplier queueValidity = null;

    private ActionManager() {
    }

    public void queueClick(@NotNull BlockPos target, @NotNull Direction side, @NotNull Vec3 hitModifier, boolean useShift) {
        if (Configs.Placement.PLACE_INTERVAL.getIntegerValue() != 0) {
            if (this.target != null) {
                System.out.println("Was not ready yet.");
                return;
            }
        }
        this.target = target;
        this.side = side;
        this.hitModifier = hitModifier;
        this.useShift = useShift;
    }

    public ActionManager sendQueue(LocalPlayer player) {
        lastInteractionResult = null;
        lastDispatchedTarget = target == null ? null : target.immutable();
        lastDispatchedSide = side;
        lastDispatchStatus = "START";
        if (target == null || side == null || hitModifier == null) {
            lastDispatchStatus = "EMPTY_QUEUE";
            clearQueue();
            return this;
        }
        // 发送前重新检查能否交互到
        if (!PlayerUtils.canInteracted(target)) {
            lastDispatchStatus = "OUT_OF_REACH";
            clearQueue();
            return this;
        }
        if (queueValidity != null && !queueValidity.getAsBoolean()) {
            lastDispatchStatus = "REJECTED_BY_SELECTION";
            clearQueue();
            return this;
        }
        boolean bucketUse = player.getMainHandItem().getItem() instanceof BucketItem;
        if (look != null && !bucketUse) {
            PacketUtils.sendLookPacket(player, look);
        }

        if (!useProtocol && !needWaitModifyLook && actionRequiresWaitModifyLook) {
            if (look != null) {
                Direction lookDirection = BlockUtils.orderedByNearest(look.yaw(), look.pitch())[0];
                if (lookDirection.getAxis().isHorizontal()) {
                    needWaitModifyLook = true;
                    lastDispatchStatus = "WAITING_FOR_LOOK";
                    return this;
                }
            }
        }

        if (needWaitModifyLook) {
            needWaitModifyLook = false;
        }

        Direction direction;
        if (look == null) {
            direction = side;
        } else {
            direction = BlockUtils.getHorizontalDirection(look.yaw());
        }
        Vec3 hitVec;
        if (!useProtocol) {
            Vec3 targetCenter = Vec3.atCenterOf(target);
            Vec3 sideOffset = Vec3.atLowerCornerOf(BlockUtils.getVector(side)).scale(0.5);
            Vec3 rotatedHitModifier = hitModifier.yRot((direction.toYRot() + 90) % 360).scale(0.5);
            hitVec = targetCenter.add(sideOffset).add(rotatedHitModifier);
        } else {
            hitVec = hitModifier;
        }
        // BucketItem.use() performs its own POV ray trace. Use the actual
        // outline-shape face, not the full-cube face, so thin blocks such as
        // closed trapdoors remain valid ray targets.
        if (bucketUse) {
            hitVec = getBucketFaceHitPoint(Reference.MINECRAFT.level, target, side, hitVec);
        }
        // Aim the real player view at the same block face represented by the
        // queued hit instead of relying on the synthetic BlockHitResult.
        PlayerLook bucketLook = bucketUse
                ? getLookAt(player.getEyePosition(), hitVec.subtract(
                        Vec3.atLowerCornerOf(BlockUtils.getVector(side)).scale(0.001)))
                : null;
        if (bucketLook != null) {
            PacketUtils.sendLookPacket(player, bucketLook);
        }
        boolean wasSneak = player.isShiftKeyDown();
        if (useShift && !wasSneak) {
            setShift(player, true);
        } else if (!useShift && wasSneak) {
            setShift(player, false);
        }
        MultiPlayerGameModeExtension gameModeExtension = (MultiPlayerGameModeExtension) Reference.MINECRAFT.gameMode;
        if (gameModeExtension != null) {
            boolean localPrediction = !Configs.Placement.PRINT_USE_PACKET.getBooleanValue();
            BlockHitResult blockHitResult = new BlockHitResult(hitVec, side, target, false);

            // A rotation packet changes the server-side view but not LocalPlayer's
            // camera fields. Vanilla BlockPlaceContext uses those fields for its
            // local prediction, so align them only for the duration of prediction.
            float previousYaw = player.getYRot();
            float previousPitch = player.getXRot();
            PlayerLook localLook = bucketUse ? bucketLook : look;
            boolean alignLocalLook = bucketUse || (localPrediction && localLook != null);
            if (alignLocalLook && localLook != null) {
                player.setYRot(localLook.yaw());
                player.setXRot(localLook.pitch());
            }
            try {
                lastInteractionResult = gameModeExtension.litematica_printer$useItemOn(
                        localPrediction, InteractionHand.MAIN_HAND, blockHitResult);
                lastDispatchStatus = localPrediction
                        ? "LOCAL_PREDICTION"
                        : "PACKET_QUEUED";
                // Vanilla's right-click-block flow falls through to useItem()
                // when useItemOn() returns PASS. BucketItem implements its
                // placement in use(), not useOn(), so omitting this fallback
                // makes every water/lava bucket click a no-op.
                if (bucketUse && InteractionResult.PASS.equals(lastInteractionResult)) {
                    lastInteractionResult = gameModeExtension.litematica_printer$useItem(
                            localPrediction, InteractionHand.MAIN_HAND);
                    lastDispatchStatus = localPrediction
                            ? "BUCKET_USE_FALLBACK"
                            : "BUCKET_USE_PACKET";
                }
            } finally {
                if (alignLocalLook) {
                    player.setYRot(previousYaw);
                    player.setXRot(previousPitch);
                }
            }
        } else {
            lastDispatchStatus = "NO_GAME_MODE_EXTENSION";
        }
        if (useShift && !wasSneak) {
            setShift(player, false);
        } else if (!useShift && wasSneak) {
            setShift(player, true);
        }
        clearQueue();
        return this;
    }

    private static Vec3 getBucketFaceHitPoint(ClientLevel level, BlockPos pos, Direction face, Vec3 fallback) {
        AABB bounds = BlockUtils.getOutlineShape(level, pos).bounds();
        if (bounds.maxX - bounds.minX < 1.0E-5
                || bounds.maxY - bounds.minY < 1.0E-5
                || bounds.maxZ - bounds.minZ < 1.0E-5) {
            return fallback;
        }
        double x = pos.getX() + (bounds.minX + bounds.maxX) * 0.5;
        double y = pos.getY() + (bounds.minY + bounds.maxY) * 0.5;
        double z = pos.getZ() + (bounds.minZ + bounds.maxZ) * 0.5;
        switch (face) {
            case DOWN -> y = pos.getY() + bounds.minY;
            case UP -> y = pos.getY() + bounds.maxY;
            case NORTH -> z = pos.getZ() + bounds.minZ;
            case SOUTH -> z = pos.getZ() + bounds.maxZ;
            case WEST -> x = pos.getX() + bounds.minX;
            case EAST -> x = pos.getX() + bounds.maxX;
        }
        return new Vec3(x, y, z);
    }

    private static PlayerLook getLookAt(Vec3 eye, Vec3 target) {
        Vec3 delta = target.subtract(eye);
        double horizontal = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
        float yaw = horizontal < 1.0E-4
                ? 0.0F
                : (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
        float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, horizontal));
        return new PlayerLook(yaw, pitch);
    }

    public void setNeedWaitModifyLookFromAction(boolean needWaitModifyLook) {
        this.actionRequiresWaitModifyLook = needWaitModifyLook;
    }

    /** 由模块提供：延迟发送的动作是否仍属于模块当前的有效选区。 */
    public void setQueueValidity(@Nullable BooleanSupplier validity) {
        this.queueValidity = validity;
    }

    public void setShift(LocalPlayer player, boolean shift) {
        //#if MC > 12105
        Input input = new Input(player.input.keyPresses.forward(), player.input.keyPresses.backward(), player.input.keyPresses.left(), player.input.keyPresses.right(), player.input.keyPresses.jump(), shift, player.input.keyPresses.sprint());
        ServerboundPlayerInputPacket packet = new ServerboundPlayerInputPacket(input);
        //#else
        //$$ ServerboundPlayerCommandPacket packet = new ServerboundPlayerCommandPacket(player, shift ? ServerboundPlayerCommandPacket.Action.PRESS_SHIFT_KEY : ServerboundPlayerCommandPacket.Action.RELEASE_SHIFT_KEY);
        //#endif
        player.setShiftKeyDown(shift);
        PacketUtils.sendPacket(packet);
    }

    public void clearQueue() {
        this.target = null;
        this.side = null;
        this.hitModifier = null;
        this.useShift = false;
        this.useProtocol = false;
        this.needWaitModifyLook = false;
        this.actionRequiresWaitModifyLook = false;
        this.look = null;
        this.queueValidity = null;
    }
}