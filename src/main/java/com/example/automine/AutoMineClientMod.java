package com.example.automine;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class AutoMineClientMod implements ClientModInitializer {
    private static final double MINE_REACH_SQ = 4.5 * 4.5;
    private static final int TUNNEL_LOOKAHEAD = 4;

    private KeyMapping toggleAutoMineKey;

    private boolean autoMineEnabled = false;
    private boolean autoWalkEnabled = true;
    private boolean holdingMoveKeys = false;
    private BlockPos selPos1 = null;
    private BlockPos selPos2 = null;
    private int mineWidth = 1;
    private int mineHeight = 1;
    private Direction tunnelDir = Direction.NORTH;
    private int tunnelBaseY = 0;
    private int tunnelCenterAxis = 0;
    private BlockPos currentMiningPos = null;
    private BlockPos cachedWalkTarget = null;
    private int walkSearchCooldown = 0;

    @Override
    public void onInitializeClient() {
        toggleAutoMineKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.automine.toggle",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_M,
                "category.automine"
        ));

        ClientSendMessageEvents.ALLOW_CHAT.register(this::onAllowChat);
        ClientTickEvents.END_CLIENT_TICK.register(this::onEndClientTick);
        HudRenderCallback.EVENT.register(this::onHudRender);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(this::onWorldRender);
    }

    private boolean onAllowChat(String rawMessage) {
        if (rawMessage == null) {
            return true;
        }
        String trimmed = rawMessage.trim();
        if (!trimmed.startsWith(":")) {
            return true;
        }

        handleCommand(Minecraft.getInstance(), trimmed.substring(1).trim());
        return false;
    }

    private void handleCommand(Minecraft client, String body) {
        LocalPlayer player = client.player;
        if (player == null) {
            return;
        }

        if (body.isEmpty()) {
            sendHelp(player);
            return;
        }

        String[] parts = body.toLowerCase(Locale.ROOT).split("\\s+");
        String cmd = parts[0];

        switch (cmd) {
            case "sel", "pos" -> handleSelCommand(player, parts);
            case "sel1", "pos1" -> {
                selPos1 = player.blockPosition();
                chat(player, "§e[AutoMine] §fĐã chọn §aGóc 1§f: " + formatPos(selPos1));
                reportSelectionSummary(player);
            }
            case "sel2", "pos2" -> {
                selPos2 = player.blockPosition();
                chat(player, "§e[AutoMine] §fĐã chọn §aGóc 2§f: " + formatPos(selPos2));
                reportSelectionSummary(player);
            }
            case "size", "mode" -> handleSizeCommand(player, parts);
            case "mine", "start" -> {
                if (autoMineEnabled) {
                    stopAutoMine(client, true);
                } else {
                    startAutoMine(client);
                }
            }
            case "stop" -> stopAutoMine(client, true);
            case "walk" -> {
                if (parts.length >= 2) {
                    if (parts[1].equals("on")) autoWalkEnabled = true;
                    else if (parts[1].equals("off")) autoWalkEnabled = false;
                } else {
                    autoWalkEnabled = !autoWalkEnabled;
                }
                if (!autoWalkEnabled) {
                    releaseMoveKeys(client);
                }
                chat(player, "§e[AutoMine] §fTự bước tới: " + (autoWalkEnabled ? "§aBẬT" : "§cTẮT"));
            }
            case "help" -> sendHelp(player);
            default -> chat(player, "§c[AutoMine] Không rõ lệnh ':" + cmd + "'. Gõ §e:help§c để xem hướng dẫn.");
        }
    }

    private void handleSelCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            chat(player, "§e[AutoMine] §fDùng: §a:sel 1§f, §a:sel 2§f hoặc §a:sel clear");
            return;
        }
        switch (parts[1]) {
            case "1" -> {
                selPos1 = player.blockPosition();
                chat(player, "§e[AutoMine] §fĐã chọn §aGóc 1§f: " + formatPos(selPos1));
                reportSelectionSummary(player);
            }
            case "2" -> {
                selPos2 = player.blockPosition();
                chat(player, "§e[AutoMine] §fĐã chọn §aGóc 2§f: " + formatPos(selPos2));
                reportSelectionSummary(player);
            }
            case "clear", "reset", "off" -> {
                selPos1 = null;
                selPos2 = null;
                cachedWalkTarget = null;
                chat(player, "§e[AutoMine] §fĐã xóa vùng chọn. Sẽ đào theo kích thước §b" + mineWidth + "x" + mineHeight + "§f.");
            }
            default -> chat(player, "§e[AutoMine] §fDùng: §a:sel 1§f, §a:sel 2§f hoặc §a:sel clear");
        }
    }

    private void handleSizeCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            chat(player, "§e[AutoMine] §fKích thước hiện tại: §b" + mineWidth + "x" + mineHeight
                    + " §7(Dùng :size 1x1, :size 2x2, :size 3x3 hoặc :size 1x2)");
            return;
        }

        String arg = parts[1];
        int w;
        int h;
        try {
            if (arg.contains("x")) {
                String[] wh = arg.split("x");
                if (wh.length != 2) {
                    throw new NumberFormatException();
                }
                w = Integer.parseInt(wh[0]);
                h = Integer.parseInt(wh[1]);
            } else {
                int n = Integer.parseInt(arg);
                w = n;
                h = n;
            }
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Sai cú pháp! Ví dụ: §e:size 1x1§c, §e:size 2x2§c, §e:size 3x3§c hoặc §e:size 1x2");
            return;
        }

        if (w < 1 || w > 5 || h < 1 || h > 5) {
            chat(player, "§c[AutoMine] Kích thước hợp lệ từ 1x1 đến 5x5.");
            return;
        }

        mineWidth = w;
        mineHeight = h;
        chat(player, "§e[AutoMine] §fĐã chỉnh kích thước đào thành §b" + mineWidth + "x" + mineHeight + "§f.");
        if (hasSelection()) {
            chat(player, "§7(Đang có vùng :sel 1/2. Gõ §e:sel clear§7 nếu muốn đào hầm " + mineWidth + "x" + mineHeight + ")");
        }
    }

    private void reportSelectionSummary(LocalPlayer player) {
        if (hasSelection()) {
            int dx = Math.abs(selPos2.getX() - selPos1.getX()) + 1;
            int dy = Math.abs(selPos2.getY() - selPos1.getY()) + 1;
            int dz = Math.abs(selPos2.getZ() - selPos1.getZ()) + 1;
            long total = (long) dx * dy * dz;
            chat(player, "§e[AutoMine] §fVùng chọn: §b" + dx + "x" + dy + "x" + dz
                    + " §7(" + total + " ô) §f— Gõ §a:mine§f hoặc bấm §aM§f để đào.");
        }
    }

    private void sendHelp(LocalPlayer player) {
        chat(player, "§e=== Lệnh AutoMine ===");
        chat(player, "§a:sel 1 §7/ §a:sel 2 §f— Chọn 2 góc vùng đào");
        chat(player, "§a:sel clear §f— Xóa vùng chọn");
        chat(player, "§a:size 1x1 §7| §a2x2 §7| §a3x3 §f— Đổi cỡ đào trước mặt");
        chat(player, "§a:mine §7(hoặc phím M) §f— Bật/tắt tự đào");
        chat(player, "§a:walk §f— Bật/tắt tự bước tới");
        chat(player, "§a:stop §f— Dừng ngay");
    }

    private void chat(LocalPlayer player, String msg) {
        player.displayClientMessage(Component.literal(msg), false);
    }

    private String formatPos(BlockPos p) {
        return "(" + p.getX() + ", " + p.getY() + ", " + p.getZ() + ")";
    }

    private boolean hasSelection() {
        return selPos1 != null && selPos2 != null;
    }

    private void onEndClientTick(Minecraft client) {
        while (toggleAutoMineKey.consumeClick()) {
            if (autoMineEnabled) {
                stopAutoMine(client, true);
            } else {
                startAutoMine(client);
            }
        }

        if (autoMineEnabled) {
            tickAutoMine(client);
        }
    }

    private void startAutoMine(Minecraft client) {
        LocalPlayer player = client.player;
        if (player == null) {
            return;
        }

        autoMineEnabled = true;
        currentMiningPos = null;
        cachedWalkTarget = null;
        walkSearchCooldown = 0;

        if (hasSelection()) {
            chat(player, "§e[AutoMine] §aBẮT ĐẦU §fđào vùng chọn §b:sel 1 -> :sel 2§f.");
        } else {
            tunnelDir = player.getDirection();
            BlockPos feet = player.blockPosition();
            tunnelCenterAxis = (tunnelDir.getAxis() == Direction.Axis.Z) ? feet.getX() : feet.getZ();

            if (mineHeight == 1) {
                if (client.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
                    tunnelBaseY = bhr.getBlockPos().getY();
                } else {
                    tunnelBaseY = feet.getY() + 1;
                }
            } else {
                tunnelBaseY = feet.getY();
            }

            chat(player, "§e[AutoMine] §aBẮT ĐẦU §fđào kích thước §b" + mineWidth + "x" + mineHeight
                    + " §fhướng §b" + tunnelDir.getName().toUpperCase(Locale.ROOT) + "§f.");
        }
    }

    private void stopAutoMine(Minecraft client, boolean notify) {
        boolean wasEnabled = autoMineEnabled;
        autoMineEnabled = false;
        currentMiningPos = null;
        cachedWalkTarget = null;
        releaseMoveKeys(client);

        if (client.gameMode != null) {
            client.gameMode.stopDestroyBlock();
        }
        if (notify && wasEnabled && client.player != null) {
            chat(client.player, "§e[AutoMine] §cĐÃ DỪNG.");
        }
    }

    private void releaseMoveKeys(Minecraft client) {
        if (holdingMoveKeys) {
            client.options.keyUp.setDown(false);
            client.options.keyJump.setDown(false);
            holdingMoveKeys = false;
        }
    }

    private void tickAutoMine(Minecraft client) {
        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        MultiPlayerGameMode gameMode = client.gameMode;
        if (player == null || level == null || gameMode == null || !player.isAlive()) {
            stopAutoMine(client, false);
            return;
        }

        if (client.screen != null) {
            releaseMoveKeys(client);
            return;
        }

        if (hasSelection()) {
            tickSelectionMine(client, player, level, gameMode);
        } else {
            tickTunnelMine(client, player, level, gameMode);
        }
    }

    private void tickSelectionMine(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode
    ) {
        int minX = Math.min(selPos1.getX(), selPos2.getX());
        int minY = Math.min(selPos1.getY(), selPos2.getY());
        int minZ = Math.min(selPos1.getZ(), selPos2.getZ());
        int maxX = Math.max(selPos1.getX(), selPos2.getX());
        int maxY = Math.max(selPos1.getY(), selPos2.getY());
        int maxZ = Math.max(selPos1.getZ(), selPos2.getZ());

        BlockPos target = null;
        if (currentMiningPos != null
                && isInside(currentMiningPos, minX, minY, minZ, maxX, maxY, maxZ)
                && isMineable(level, currentMiningPos)
                && isWithinMineReach(player, currentMiningPos)) {
            target = currentMiningPos;
        }

        if (target == null) {
            target = findSelectionTargetInReach(player, level, minX, minY, minZ, maxX, maxY, maxZ);
        }

        if (target != null) {
            releaseMoveKeys(client);
            cachedWalkTarget = null;
            mineTargetBlock(player, level, gameMode, target);
            return;
        }

        if (currentMiningPos != null) {
            currentMiningPos = null;
            gameMode.stopDestroyBlock();
        }

        if (!autoWalkEnabled) {
            releaseMoveKeys(client);
            return;
        }

        if (cachedWalkTarget == null
                || !isInside(cachedWalkTarget, minX, minY, minZ, maxX, maxY, maxZ)
                || !isMineable(level, cachedWalkTarget)) {
            if (walkSearchCooldown > 0) {
                walkSearchCooldown--;
                return;
            }
            cachedWalkTarget = findNearestSelectionBlock(player, level, minX, minY, minZ, maxX, maxY, maxZ);
            walkSearchCooldown = 5;
        }

        if (cachedWalkTarget == null) {
            chat(player, "§e[AutoMine] §aĐã đào xong toàn bộ vùng chọn!");
            stopAutoMine(client, false);
            return;
        }

        walkToward(client, player, level, cachedWalkTarget);
    }

    private void tickTunnelMine(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode
    ) {
        BlockPos feet = player.blockPosition();
        Direction right = tunnelDir.getClockWise();
        int startOffset = -(mineWidth - 1) / 2;

        BlockPos target = null;
        if (currentMiningPos != null
                && isMineable(level, currentMiningPos)
                && isWithinMineReach(player, currentMiningPos)) {
            target = currentMiningPos;
        }

        if (target == null) {
            BlockPos anchor = getTunnelAnchor(feet);
            outer:
            for (int dist = 0; dist <= TUNNEL_LOOKAHEAD; dist++) {
                for (int yOff = mineHeight - 1; yOff >= 0; yOff--) {
                    for (int w = 0; w < mineWidth; w++) {
                        int lat = startOffset + w;
                        BlockPos pos = anchor
                                .relative(tunnelDir, dist)
                                .relative(right, lat)
                                .offset(0, yOff, 0);

                        if (isMineable(level, pos) && isWithinMineReach(player, pos)) {
                            target = pos;
                            break outer;
                        }
                    }
                }
            }
        }

        if (target != null) {
            releaseMoveKeys(client);
            mineTargetBlock(player, level, gameMode, target);
            return;
        }

        if (currentMiningPos != null) {
            currentMiningPos = null;
            gameMode.stopDestroyBlock();
        }

        if (!autoWalkEnabled || mineHeight < 2) {
            releaseMoveKeys(client);
            return;
        }

        BlockPos nextStep = getTunnelAnchor(feet).relative(tunnelDir, 2);
        walkToward(client, player, level, nextStep);
    }

    private BlockPos getTunnelAnchor(BlockPos feet) {
        if (tunnelDir.getAxis() == Direction.Axis.Z) {
            return new BlockPos(tunnelCenterAxis, tunnelBaseY, feet.getZ());
        } else {
            return new BlockPos(feet.getX(), tunnelBaseY, tunnelCenterAxis);
        }
    }

    private BlockPos findSelectionTargetInReach(
            LocalPlayer player,
            ClientLevel level,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ
    ) {
        BlockPos feet = player.blockPosition();
        int sx1 = Math.max(minX, feet.getX() - 5);
        int sx2 = Math.min(maxX, feet.getX() + 5);
        int sy1 = Math.max(minY, feet.getY() - 4);
        int sy2 = Math.min(maxY, feet.getY() + 6);
        int sz1 = Math.max(minZ, feet.getZ() - 5);
        int sz2 = Math.min(maxZ, feet.getZ() + 5);

        Vec3 eyePos = player.getEyePosition();
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        int bestY = Integer.MIN_VALUE;

        for (int y = sy2; y >= sy1; y--) {
            if (best != null && y < bestY) {
                break;
            }
            for (int x = sx1; x <= sx2; x++) {
                for (int z = sz1; z <= sz2; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    double distSq = eyePos.distanceToSqr(x + 0.5, y + 0.5, z + 0.5);
                    if (distSq > MINE_REACH_SQ) {
                        continue;
                    }
                    if (!isMineable(level, pos)) {
                        continue;
                    }
                    if (distSq < bestDistSq) {
                        bestDistSq = distSq;
                        best = pos;
                        bestY = y;
                    }
                }
            }
        }
        return best;
    }

    private BlockPos findNearestSelectionBlock(
            LocalPlayer player,
            ClientLevel level,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ
    ) {
        BlockPos feet = player.blockPosition();
        int sx1 = Math.max(minX, feet.getX() - 24);
        int sx2 = Math.min(maxX, feet.getX() + 24);
        int sy1 = Math.max(minY, feet.getY() - 12);
        int sy2 = Math.min(maxY, feet.getY() + 12);
        int sz1 = Math.max(minZ, feet.getZ() - 24);
        int sz2 = Math.min(maxZ, feet.getZ() + 24);

        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int y = sy2; y >= sy1; y--) {
            for (int x = sx1; x <= sx2; x++) {
                for (int z = sz1; z <= sz2; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!isMineable(level, pos)) {
                        continue;
                    }
                    double d = feet.distSqr(pos);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = pos;
                    }
                }
            }
        }
        return best;
    }

    private void mineTargetBlock(
            LocalPlayer player,
            ClientLevel level,
            MultiPlayerGameMode gameMode,
            BlockPos target
    ) {
        BlockState state = level.getBlockState(target);
        selectBestTool(player, state);

        lookAt(player, Vec3.atCenterOf(target));

        Direction face = getBestMiningFace(player.getEyePosition(), target);
        if (!target.equals(currentMiningPos)) {
            gameMode.startDestroyBlock(target, face);
            currentMiningPos = target;
        } else {
            gameMode.continueDestroyBlock(target, face);
        }
        player.swing(InteractionHand.MAIN_HAND);
    }

    private void walkToward(Minecraft client, LocalPlayer player, ClientLevel level, BlockPos target) {
        double dx = (target.getX() + 0.5) - player.getX();
        double dz = (target.getZ() + 0.5) - player.getZ();
        double horizSq = dx * dx + dz * dz;

        if (horizSq < 0.25) {
            releaseMoveKeys(client);
            return;
        }

        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        player.setYRot(yaw);
        player.setXRot(0.0f);

        Direction moveDir = player.getDirection();
        BlockPos frontFeet = player.blockPosition().relative(moveDir);
        if (isLava(level, frontFeet) || isLava(level, frontFeet.above()) || isLava(level, frontFeet.below())) {
            chat(player, "§c[AutoMine] Phát hiện dung nham phía trước — đã tự dừng!");
            stopAutoMine(client, false);
            return;
        }

        client.options.keyUp.setDown(true);
        boolean needJump = !level.getBlockState(frontFeet).getCollisionShape(level, frontFeet).isEmpty()
                && level.getBlockState(frontFeet.above()).getCollisionShape(level, frontFeet.above()).isEmpty();
        client.options.keyJump.setDown(needJump);
        holdingMoveKeys = true;
    }

    private boolean isLava(ClientLevel level, BlockPos pos) {
        return level.getBlockState(pos).getFluidState().is(FluidTags.LAVA);
    }

    private void selectBestTool(LocalPlayer player, BlockState targetState) {
        int bestSlot = player.getInventory().selected;
        float bestScore = getToolScore(player.getInventory().getItem(bestSlot), targetState);

        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (stack.isEmpty()) continue;
            float score = getToolScore(stack, targetState);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }
        player.getInventory().selected = bestSlot;
    }

    private float getToolScore(ItemStack stack, BlockState state) {
        float speed = stack.getDestroySpeed(state);
        if (stack.isCorrectToolForDrops(state)) {
            speed += 5.0f;
        }
        return speed;
    }

    private void lookAt(LocalPlayer player, Vec3 target) {
        Vec3 eye = player.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);

        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));

        player.setYRot(yaw);
        player.setXRot(Mth.clamp(pitch, -90.0f, 90.0f));
    }

    private Direction getBestMiningFace(Vec3 eyePos, BlockPos pos) {
        double dx = eyePos.x - (pos.getX() + 0.5);
        double dy = eyePos.y - (pos.getY() + 0.5);
        double dz = eyePos.z - (pos.getZ() + 0.5);
        double ax = Math.abs(dx);
        double ay = Math.abs(dy);
        double az = Math.abs(dz);
        if (ay >= ax && ay >= az) {
            return dy >= 0 ? Direction.UP : Direction.DOWN;
        } else if (ax >= az) {
            return dx >= 0 ? Direction.EAST : Direction.WEST;
        } else {
            return dz >= 0 ? Direction.SOUTH : Direction.NORTH;
        }
    }

    private boolean isMineable(ClientLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || !state.getFluidState().isEmpty()) {
            return false;
        }
        return state.getDestroySpeed(level, pos) >= 0.0f;
    }

    private boolean isWithinMineReach(LocalPlayer player, BlockPos pos) {
        return player.getEyePosition().distanceToSqr(
                pos.getX() + 0.5,
                pos.getY() + 0.5,
                pos.getZ() + 0.5
        ) <= MINE_REACH_SQ;
    }

    private boolean isInside(BlockPos pos, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return pos.getX() >= minX && pos.getX() <= maxX
                && pos.getY() >= minY && pos.getY() <= maxY
                && pos.getZ() >= minZ && pos.getZ() <= maxZ;
    }

    private void onWorldRender(WorldRenderContext context) {
        Minecraft client = Minecraft.getInstance();
        if (client.level == null) {
            return;
        }

        boolean drawSelection = (selPos1 != null || selPos2 != null);
        boolean drawMining = (currentMiningPos != null);
        boolean drawTunnelPreview = (autoMineEnabled && !hasSelection() && client.player != null);

        if (!drawSelection && !drawMining && !drawTunnelPreview) {
            return;
        }

        PoseStack poseStack = context.matrixStack();
        MultiBufferSource consumers = context.consumers();
        if (poseStack == null || consumers == null) {
            return;
        }

        Vec3 cam = context.camera().getPosition();
        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);

        VertexConsumer buffer = consumers.getBuffer(RenderType.lines());
        PoseStack.Pose pose = poseStack.last();

        if (hasSelection()) {
            int minX = Math.min(selPos1.getX(), selPos2.getX());
            int minY = Math.min(selPos1.getY(), selPos2.getY());
            int minZ = Math.min(selPos1.getZ(), selPos2.getZ());
            int maxX = Math.max(selPos1.getX(), selPos2.getX());
            int maxY = Math.max(selPos1.getY(), selPos2.getY());
            int maxZ = Math.max(selPos1.getZ(), selPos2.getZ());
            drawBox(buffer, pose, minX, minY, minZ, maxX + 1, maxY + 1, maxZ + 1, 1.0f, 0.9f, 0.1f, 0.95f);
        } else if (selPos1 != null) {
            drawBox(buffer, pose,
                    selPos1.getX(), selPos1.getY(), selPos1.getZ(),
                    selPos1.getX() + 1, selPos1.getY() + 1, selPos1.getZ() + 1,
                    1.0f, 0.9f, 0.1f, 0.95f);
        } else if (selPos2 != null) {
            drawBox(buffer, pose,
                    selPos2.getX(), selPos2.getY(), selPos2.getZ(),
                    selPos2.getX() + 1, selPos2.getY() + 1, selPos2.getZ() + 1,
                    1.0f, 0.9f, 0.1f, 0.95f);
        }

        if (drawTunnelPreview) {
            BlockPos anchor = getTunnelAnchor(client.player.blockPosition());
            Direction right = tunnelDir.getClockWise();
            int startOffset = -(mineWidth - 1) / 2;
            BlockPos c1 = anchor.relative(right, startOffset);
            BlockPos c2 = anchor
                    .relative(tunnelDir, TUNNEL_LOOKAHEAD)
                    .relative(right, startOffset + mineWidth - 1)
                    .offset(0, mineHeight - 1, 0);
            drawBox(buffer, pose,
                    Math.min(c1.getX(), c2.getX()),
                    Math.min(c1.getY(), c2.getY()),
                    Math.min(c1.getZ(), c2.getZ()),
                    Math.max(c1.getX(), c2.getX()) + 1,
                    Math.max(c1.getY(), c2.getY()) + 1,
                    Math.max(c1.getZ(), c2.getZ()) + 1,
                    1.0f, 0.85f, 0.0f, 0.9f);
        }

        if (drawMining) {
            float eps = 0.005f;
            drawBox(buffer, pose,
                    currentMiningPos.getX() - eps,
                    currentMiningPos.getY() - eps,
                    currentMiningPos.getZ() - eps,
                    currentMiningPos.getX() + 1.0f + eps,
                    currentMiningPos.getY() + 1.0f + eps,
                    currentMiningPos.getZ() + 1.0f + eps,
                    1.0f, 0.15f, 0.15f, 1.0f);
        }

        poseStack.popPose();
    }

    private static void drawBox(
            VertexConsumer buffer, PoseStack.Pose pose,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float r, float g, float b, float a
    ) {
        drawLine(buffer, pose, x1, y1, z1, x2, y1, z1, r, g, b, a);
        drawLine(buffer, pose, x2, y1, z1, x2, y1, z2, r, g, b, a);
        drawLine(buffer, pose, x2, y1, z2, x1, y1, z2, r, g, b, a);
        drawLine(buffer, pose, x1, y1, z2, x1, y1, z1, r, g, b, a);

        drawLine(buffer, pose, x1, y2, z1, x2, y2, z1, r, g, b, a);
        drawLine(buffer, pose, x2, y2, z1, x2, y2, z2, r, g, b, a);
        drawLine(buffer, pose, x2, y2, z2, x1, y2, z2, r, g, b, a);
        drawLine(buffer, pose, x1, y2, z2, x1, y2, z1, r, g, b, a);

        drawLine(buffer, pose, x1, y1, z1, x1, y2, z1, r, g, b, a);
        drawLine(buffer, pose, x2, y1, z1, x2, y2, z1, r, g, b, a);
        drawLine(buffer, pose, x2, y1, z2, x2, y2, z2, r, g, b, a);
        drawLine(buffer, pose, x1, y1, z2, x1, y2, z2, r, g, b, a);
    }

    private static void drawLine(
            VertexConsumer buffer, PoseStack.Pose pose,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float r, float g, float b, float a
    ) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        float dz = z2 - z1;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        float nx = len > 0 ? dx / len : 0f;
        float ny = len > 0 ? dy / len : 1f;
        float nz = len > 0 ? dz / len : 0f;

        buffer.addVertex(pose, x1, y1, z1).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
        buffer.addVertex(pose, x2, y2, z2).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
    }

    private void onHudRender(GuiGraphics guiGraphics, DeltaTracker deltaTracker) {
        Minecraft client = Minecraft.getInstance();
        if (client.options.hideGui) {
            return;
        }

        if (!autoMineEnabled && selPos1 == null && selPos2 == null) {
            return;
        }

        List<String> lines = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();

        String modeText = hasSelection() ? "SEL" : (mineWidth + "x" + mineHeight);
        lines.add("AutoMine [M]: " + (autoMineEnabled ? "ON" : "OFF") + " (" + modeText + ")");
        colors.add(autoMineEnabled ? 0xFFFFFF55 : 0xFFAAAAAA);

        if (hasSelection()) {
            int dx = Math.abs(selPos2.getX() - selPos1.getX()) + 1;
            int dy = Math.abs(selPos2.getY() - selPos1.getY()) + 1;
            int dz = Math.abs(selPos2.getZ() - selPos1.getZ()) + 1;
            lines.add("Region: " + dx + "x" + dy + "x" + dz + " | Walk: " + (autoWalkEnabled ? "ON" : "OFF"));
            colors.add(0xFF55FF55);
        }

        Font font = client.font;
        int x = 10;
        int y = 10;
        int padding = 4;
        int lineHeight = font.lineHeight + 2;
        int boxWidth = 0;
        for (String line : lines) {
            boxWidth = Math.max(boxWidth, font.width(line));
        }

        guiGraphics.fill(
                x - padding,
                y - padding,
                x + boxWidth + padding,
                y + lineHeight * lines.size() + padding - 2,
                0x90000000
        );

        for (int i = 0; i < lines.size(); i++) {
            guiGraphics.drawString(font, lines.get(i), x, y + lineHeight * i, colors.get(i), true);
        }
    }
}
