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
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

public class AutoMineClientMod implements ClientModInitializer {
    private static final double MINE_REACH = 4.0;
    private static final double MINE_REACH_SQ = MINE_REACH * MINE_REACH;
    private static final int TUNNEL_LOOKAHEAD = 3;
    private static final int MIN_TOOL_DURABILITY = 15;
    private static final double TELEPORT_DETECT_SQ = 6.0 * 6.0;

    private final Random random = new Random();
    private KeyMapping toggleAutoMineKey;

    // Trạng thái chung & phím đang giữ
    private boolean autoMineEnabled = false;
    private boolean autoWalkEnabled = true;
    private boolean holdingMoveKeys = false;
    private boolean holdingAttackKey = false;
    private boolean holdingUseKey = false;

    // Cấu hình vùng đào & khoảng cách
    private BlockPos selPos1 = null;
    private BlockPos selPos2 = null;
    private int mineWidth = 1;
    private int mineHeight = 1;
    private double approachDistance = 1.6;
    private String blockFilter = null;

    // Cấu hình Auto-Eat
    private boolean autoEatEnabled = true;
    private int eatThreshold = 14; // <= 7 đùi gà sẽ tự ăn
    private boolean isEating = false;
    private int preEatSlot = 0;
    private int eatTicks = 0;
    private int noFoodWarnCooldown = 0;

    // Cấu hình Auto-Leave (an toàn người chơi / staff)
    private boolean autoLeaveEnabled = true;
    private double safeRadius = 48.0;
    private final Set<String> friendNames = new HashSet<>();
    private Vec3 lastSafetyPos = null;

    // Trạng thái hầm & mục tiêu hiện tại
    private Direction tunnelDir = Direction.NORTH;
    private int tunnelBaseY = 0;
    private int tunnelCenterAxis = 0;

    private BlockPos currentMiningPos = null;
    private Vec3 currentAimPoint = null;
    private BlockPos cachedWalkTarget = null;
    private int walkSearchCooldown = 0;
    private int toolSwitchCooldown = 0;
    private int stuckTicks = 0;
    private int approachStuckTicks = 0;
    private Vec3 lastPlayerPos = Vec3.ZERO;

    @Override
    public void onInitializeClient() {
        toggleAutoMineKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.automine.toggle",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_M,
                "category.automine"
        ));

        ClientSendMessageEvents.ALLOW_CHAT.register(this::onAllowChat);
        ClientTickEvents.START_CLIENT_TICK.register(this::onStartClientTick);
        HudRenderCallback.EVENT.register(this::onHudRender);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(this::onWorldRender);
    }

    // ==================== LỆNH CHAT ====================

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
            case "dist", "range" -> handleDistCommand(player, parts);
            case "filter" -> handleFilterCommand(player, parts);
            case "eat", "food" -> handleEatCommand(client, player, parts);
            case "safe", "leave", "out" -> handleSafeCommand(player, parts);
            case "friend", "wl" -> handleFriendCommand(player, parts);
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
                chat(player, "§e[AutoMine] §fĐã xóa vùng chọn. Chuyển sang đào §b" + mineWidth + "x" + mineHeight + "§f.");
            }
            default -> chat(player, "§e[AutoMine] §fDùng: §a:sel 1§f, §a:sel 2§f hoặc §a:sel clear");
        }
    }

    private void handleSizeCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            chat(player, "§e[AutoMine] §fKích thước hiện tại: §b" + mineWidth + "x" + mineHeight
                    + " §7(:size 1x1, 2x2, 3x3, 1x2)");
            return;
        }

        String arg = parts[1];
        int w;
        int h;
        try {
            if (arg.contains("x")) {
                String[] wh = arg.split("x");
                if (wh.length != 2) throw new NumberFormatException();
                w = Integer.parseInt(wh[0]);
                h = Integer.parseInt(wh[1]);
            } else {
                int n = Integer.parseInt(arg);
                w = n;
                h = n;
            }
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Sai cú pháp! Ví dụ: §e:size 1x1§c, §e:size 2x2§c, §e:size 3x3");
            return;
        }

        if (w < 1 || w > 5 || h < 1 || h > 5) {
            chat(player, "§c[AutoMine] Kích thước hợp lệ từ 1x1 đến 5x5.");
            return;
        }

        mineWidth = w;
        mineHeight = h;
        chat(player, "§e[AutoMine] §fĐã chỉnh kích thước thành §b" + mineWidth + "x" + mineHeight + "§f.");
    }

    private void handleDistCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            chat(player, String.format(Locale.ROOT,
                    "§e[AutoMine] §fKhoảng cách đứng đào hiện tại: §b%.1f §7(Dùng :dist 1.2 đến 4.0)",
                    approachDistance));
            return;
        }
        try {
            double val = Double.parseDouble(parts[1]);
            if (val < 1.0 || val > 4.0) {
                chat(player, "§c[AutoMine] Nhập khoảng cách từ §e1.0§c (sát mặt) đến §e4.0§c (đứng xa).");
                return;
            }
            approachDistance = val;
            chat(player, String.format(Locale.ROOT,
                    "§e[AutoMine] §fĐã chỉnh khoảng cách đứng đào thành §b%.1f§f ô.",
                    approachDistance));
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Sai cú pháp! Ví dụ: §e:dist 1.5§c hoặc §e:dist 2.0");
        }
    }

    private void handleFilterCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2 || parts[1].equals("clear") || parts[1].equals("off") || parts[1].equals("all")) {
            blockFilter = null;
            chat(player, "§e[AutoMine] §fĐã tắt bộ lọc (đào tất cả block).");
            return;
        }
        blockFilter = parts[1];
        chat(player, "§e[AutoMine] §fChỉ đào block có tên chứa: §b" + blockFilter);
    }

    private void handleEatCommand(Minecraft client, LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            autoEatEnabled = !autoEatEnabled;
            if (!autoEatEnabled) {
                isEating = false;
                releaseUseKey(client);
            }
            chat(player, "§e[AutoMine] §fTự ăn khi đói: " + (autoEatEnabled ? "§aBẬT" : "§cTẮT")
                    + " §7(ngưỡng ≤ " + eatThreshold + "/20)");
            return;
        }

        if (parts[1].equals("on")) {
            autoEatEnabled = true;
            chat(player, "§e[AutoMine] §fTự ăn khi đói: §aBẬT §7(ngưỡng ≤ " + eatThreshold + "/20)");
            return;
        }
        if (parts[1].equals("off")) {
            autoEatEnabled = false;
            isEating = false;
            releaseUseKey(client);
            chat(player, "§e[AutoMine] §fTự ăn khi đói: §cTẮT");
            return;
        }

        try {
            int level = Integer.parseInt(parts[1]);
            if (level < 4 || level > 19) {
                chat(player, "§c[AutoMine] Nhập ngưỡng đói từ §e4§c đến §e19§c (mặc định 14 = 7 đùi gà).");
                return;
            }
            eatThreshold = level;
            autoEatEnabled = true;
            chat(player, "§e[AutoMine] §fĐã bật tự ăn khi thanh đói ≤ §b" + eatThreshold + "/20§f.");
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Dùng: §e:eat on/off§c hoặc §e:eat 14");
        }
    }

    private void handleSafeCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            autoLeaveEnabled = !autoLeaveEnabled;
            chat(player, "§e[AutoMine] §fTự out khi gặp người/staff: "
                    + (autoLeaveEnabled ? "§aBẬT" : "§cTẮT")
                    + String.format(Locale.ROOT, " §7(bán kính %.0f ô)", safeRadius));
            return;
        }

        if (parts[1].equals("on")) {
            autoLeaveEnabled = true;
            chat(player, String.format(Locale.ROOT,
                    "§e[AutoMine] §fTự out khi gặp người/staff: §aBẬT §7(bán kính %.0f ô)", safeRadius));
            return;
        }
        if (parts[1].equals("off")) {
            autoLeaveEnabled = false;
            chat(player, "§e[AutoMine] §fTự out khi gặp người/staff: §cTẮT");
            return;
        }

        try {
            double r = Double.parseDouble(parts[1]);
            if (r < 8.0 || r > 128.0) {
                chat(player, "§c[AutoMine] Bán kính hợp lệ từ §e8§c đến §e128§c ô.");
                return;
            }
            safeRadius = r;
            autoLeaveEnabled = true;
            chat(player, String.format(Locale.ROOT,
                    "§e[AutoMine] §fĐã bật tự out khi có người trong bán kính §b%.0f§f ô.", safeRadius));
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Dùng: §e:safe on/off§c hoặc §e:safe 48");
        }
    }

    private void handleFriendCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            if (friendNames.isEmpty()) {
                chat(player, "§e[AutoMine] §fDanh sách bạn bè trống. Dùng: §a:friend <tên>");
            } else {
                chat(player, "§e[AutoMine] §fBạn bè không bị out: §b" + String.join(", ", friendNames));
            }
            return;
        }
        if (parts[1].equals("clear") || parts[1].equals("reset")) {
            friendNames.clear();
            chat(player, "§e[AutoMine] §fĐã xóa toàn bộ danh sách bạn bè.");
            return;
        }
        String name = parts[1];
        if (friendNames.contains(name)) {
            friendNames.remove(name);
            chat(player, "§e[AutoMine] §fĐã xóa §c" + name + " §fkhỏi danh sách bạn bè.");
        } else {
            friendNames.add(name);
            chat(player, "§e[AutoMine] §fĐã thêm §a" + name + " §fvào danh sách bạn bè (sẽ không out khi gặp).");
        }
    }

    private void reportSelectionSummary(LocalPlayer player) {
        if (hasSelection()) {
            int dx = Math.abs(selPos2.getX() - selPos1.getX()) + 1;
            int dy = Math.abs(selPos2.getY() - selPos1.getY()) + 1;
            int dz = Math.abs(selPos2.getZ() - selPos1.getZ()) + 1;
            long total = (long) dx * dy * dz;
            chat(player, "§e[AutoMine] §fVùng chọn: §b" + dx + "x" + dy + "x" + dz
                    + " §7(" + total + " ô) §f— Gõ §a:mine§f hoặc bấm §aM§f.");
        }
    }

    private void sendHelp(LocalPlayer player) {
        chat(player, "§e=== AutoMine v2.2 (Legit + Eat + SafeOut) ===");
        chat(player, "§a:sel 1 §7/ §a:sel 2 §7/ §a:sel clear §f— Chọn vùng đào");
        chat(player, "§a:size 1x1 §7| §a2x2 §7| §a3x3 §f— Đổi cỡ hầm | §a:dist 1.2..4.0");
        chat(player, "§a:eat [4..19|off] §f— Tự ăn khi đói (rút cả balo)");
        chat(player, "§a:safe [8..128|off] §f— Tự out khi gặp người/staff");
        chat(player, "§a:friend <tên> §f— Thêm bạn không bị out");
        chat(player, "§a:filter <tên> §f— Lọc block | §a:mine [M] §f— Bật/tắt | §a:stop");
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

    // ==================== VÒNG LẶP CHÍNH ====================

    private void onStartClientTick(Minecraft client) {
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
        currentAimPoint = null;
        cachedWalkTarget = null;
        walkSearchCooldown = 0;
        toolSwitchCooldown = 0;
        stuckTicks = 0;
        approachStuckTicks = 0;
        isEating = false;
        eatTicks = 0;
        noFoodWarnCooldown = 0;
        lastPlayerPos = player.position();
        lastSafetyPos = player.position();

        if (hasSelection()) {
            chat(player, "§e[AutoMine] §aBẮT ĐẦU §fđào vùng chọn.");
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

            chat(player, "§e[AutoMine] §aBẮT ĐẦU §fđào §b" + mineWidth + "x" + mineHeight
                    + " §fhướng §b" + tunnelDir.getName().toUpperCase(Locale.ROOT) + "§f.");
        }
    }

    private void stopAutoMine(Minecraft client, boolean notify) {
        boolean wasEnabled = autoMineEnabled;
        autoMineEnabled = false;
        currentMiningPos = null;
        currentAimPoint = null;
        cachedWalkTarget = null;
        isEating = false;
        eatTicks = 0;
        lastSafetyPos = null;
        releaseMoveKeys(client);
        releaseAttackKey(client);
        releaseUseKey(client);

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

    private void releaseAttackKey(Minecraft client) {
        if (holdingAttackKey) {
            client.options.keyAttack.setDown(false);
            holdingAttackKey = false;
        }
    }

    private void releaseUseKey(Minecraft client) {
        if (holdingUseKey) {
            client.options.keyUse.setDown(false);
            holdingUseKey = false;
        }
    }

    private void setActiveTarget(LocalPlayer player, BlockPos pos, Vec3 aimPoint) {
        if (!pos.equals(currentMiningPos)) {
            currentMiningPos = pos;
            approachStuckTicks = 0;
            lastPlayerPos = player.position();
        }
        currentAimPoint = aimPoint;
    }

    private void tickAutoMine(Minecraft client) {
        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        if (player == null || level == null || !player.isAlive()) {
            stopAutoMine(client, false);
            return;
        }

        // 1. Ưu tiên cao nhất: kiểm tra người chơi / staff / dịch chuyển đột ngột để OUT NGAY
        if (autoLeaveEnabled && checkAndLeaveIfUnsafe(client, player, level)) {
            return;
        }

        // Dừng tạm khi mở chat / rương / túi đồ
        if (client.screen != null) {
            releaseMoveKeys(client);
            releaseAttackKey(client);
            releaseUseKey(client);
            return;
        }

        if (noFoodWarnCooldown > 0) {
            noFoodWarnCooldown--;
        }

        if (toolSwitchCooldown > 0) {
            toolSwitchCooldown--;
            releaseAttackKey(client);
            return;
        }

        // 2. Kiểm tra thanh đói & tự ăn
        if (autoEatEnabled && handleAutoEat(client, player)) {
            return;
        }

        // 3. Tiếp tục đào
        if (hasSelection()) {
            tickSelectionMine(client, player, level);
        } else {
            tickTunnelMine(client, player, level);
        }
    }

    // ==================== TỰ OUT KHI GẶP NGƯỜI CHƠI / STAFF ====================

    private boolean checkAndLeaveIfUnsafe(Minecraft client, LocalPlayer player, ClientLevel level) {
        // Kiểm tra bị dịch chuyển đột ngột (> 6 ô trong 1 tick -> nghi vấn staff kéo đi check)
        if (lastSafetyPos != null && player.position().distanceToSqr(lastSafetyPos) > TELEPORT_DETECT_SQ) {
            emergencyDisconnect(client, "§c[AutoMine] Đã tự out: Bị dịch chuyển đột ngột (nghi vấn Staff check)!");
            return true;
        }
        lastSafetyPos = player.position();

        // Quét toàn bộ người chơi (bao gồm người tàng hình, NPC check, staff hiện hình)
        double safeRadiusSq = safeRadius * safeRadius;
        for (AbstractClientPlayer other : level.players()) {
            if (other == player || other.getUUID().equals(player.getUUID())) {
                continue;
            }
            String otherName = other.getName().getString();
            if (friendNames.contains(otherName.toLowerCase(Locale.ROOT))) {
                continue;
            }
            double distSq = player.distanceToSqr(other);
            if (distSq <= safeRadiusSq) {
                double dist = Math.sqrt(distSq);
                emergencyDisconnect(client, String.format(Locale.ROOT,
                        "§c[AutoMine] Đã tự out: Phát hiện %s ở gần (%.1f ô)!", otherName, dist));
                return true;
            }
        }
        return false;
    }

    private void emergencyDisconnect(Minecraft client, String reason) {
        stopAutoMine(client, false);
        ClientPacketListener conn = client.getConnection();
        if (conn != null) {
            conn.getConnection().disconnect(Component.literal(reason));
        }
    }

    // ==================== TỰ TÌM ĐỒ ĂN & ĂN KHI ĐÓI ====================

    private boolean handleAutoEat(Minecraft client, LocalPlayer player) {
        if (player.getAbilities().instabuild) {
            return false; // Creative không cần ăn
        }

        int foodLevel = player.getFoodData().getFoodLevel();

        // Đang trong quá trình ăn
        if (isEating) {
            releaseAttackKey(client);
            releaseMoveKeys(client);

            boolean fullEnough = foodLevel >= 19;
            boolean stillHoldingFood = isGoodFood(player.getMainHandItem());
            if (fullEnough || !stillHoldingFood || eatTicks > 70) {
                releaseUseKey(client);
                isEating = false;
                eatTicks = 0;
                if (preEatSlot >= 0 && preEatSlot < 9) {
                    player.getInventory().selected = preEatSlot;
                }
                toolSwitchCooldown = 2 + random.nextInt(3);
                return true;
            }

            client.options.keyUse.setDown(true);
            holdingUseKey = true;
            eatTicks++;
            return true;
        }

        // Chưa đói tới ngưỡng
        if (foodLevel > eatThreshold) {
            return false;
        }

        // 1. Tìm đồ ăn ngon nhất trên hotbar (0..8)
        int foodHotbarSlot = findBestFoodInRange(player, 0, 9);
        if (foodHotbarSlot != -1) {
            releaseAttackKey(client);
            releaseMoveKeys(client);
            preEatSlot = player.getInventory().selected;
            player.getInventory().selected = foodHotbarSlot;
            isEating = true;
            eatTicks = 0;
            toolSwitchCooldown = 2 + random.nextInt(3); // Đợi 2-4 tick rồi mới bấm chuột phải ăn
            return true;
        }

        // 2. Hotbar hết -> tự rút đồ ăn ngon nhất từ balo (9..35) xuống hotbar
        MultiPlayerGameMode gameMode = client.gameMode;
        if (gameMode != null && player.containerMenu == player.inventoryMenu) {
            int foodInvSlot = findBestFoodInRange(player, 9, 36);
            if (foodInvSlot != -1) {
                releaseAttackKey(client);
                releaseMoveKeys(client);
                int targetHotbarSlot = pickSafeFoodHotbarSlot(player);
                preEatSlot = player.getInventory().selected;

                gameMode.handleInventoryMouseClick(
                        player.inventoryMenu.containerId,
                        foodInvSlot,
                        targetHotbarSlot,
                        ClickType.SWAP,
                        player
                );
                player.getInventory().selected = targetHotbarSlot;
                isEating = true;
                eatTicks = 0;
                toolSwitchCooldown = 3 + random.nextInt(3);
                return true;
            }
        }

        // Hết sạch đồ ăn trong cả túi -> cảnh báo định kỳ (không spam)
        if (noFoodWarnCooldown == 0) {
            chat(player, "§e[AutoMine] §cĐang đói (" + foodLevel + "/20) nhưng không còn đồ ăn trong túi!");
            noFoodWarnCooldown = 600; // Nhắc lại sau 30 giây
        }
        return false;
    }

    private int findBestFoodInRange(LocalPlayer player, int startInclusive, int endExclusive) {
        int bestSlot = -1;
        int bestNutrition = -1;

        for (int slot = startInclusive; slot < endExclusive; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (!isGoodFood(stack)) {
                continue;
            }
            FoodProperties food = stack.get(DataComponents.FOOD);
            if (food != null && food.nutrition() > bestNutrition) {
                bestNutrition = food.nutrition();
                bestSlot = slot;
            }
        }
        return bestSlot;
    }

    private boolean isGoodFood(ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        FoodProperties food = stack.get(DataComponents.FOOD);
        if (food == null || food.nutrition() <= 0) {
            return false;
        }
        Item item = stack.getItem();
        return item != Items.ROTTEN_FLESH
                && item != Items.SPIDER_EYE
                && item != Items.PUFFERFISH
                && item != Items.POISONOUS_POTATO
                && item != Items.CHORUS_FRUIT
                && item != Items.SUSPICIOUS_STEW;
    }

    private int pickSafeFoodHotbarSlot(LocalPlayer player) {
        // 1. Ưu tiên ô trống
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getItem(slot).isEmpty()) {
                return slot;
            }
        }
        // 2. Ưu tiên ô đang chứa block (tránh đổi mất cúp/xẻng/kiếm)
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getItem(slot).getItem() instanceof BlockItem) {
                return slot;
            }
        }
        // 3. Ưu tiên bất kỳ ô nào không phải dụng cụ có độ bền
        for (int slot = 0; slot < 9; slot++) {
            if (!player.getInventory().getItem(slot).isDamageableItem()) {
                return slot;
            }
        }
        // 4. Dự phòng: ô cuối thanh hotbar
        return 8;
    }

    // ==================== CHẾ ĐỘ VÙNG CHỌN (:sel 1 / :sel 2) ====================

    private void tickSelectionMine(Minecraft client, LocalPlayer player, ClientLevel level) {
        int minX = Math.min(selPos1.getX(), selPos2.getX());
        int minY = Math.min(selPos1.getY(), selPos2.getY());
        int minZ = Math.min(selPos1.getZ(), selPos2.getZ());
        int maxX = Math.max(selPos1.getX(), selPos2.getX());
        int maxY = Math.max(selPos1.getY(), selPos2.getY());
        int maxZ = Math.max(selPos1.getZ(), selPos2.getZ());

        if (currentMiningPos != null) {
            Vec3 vis = null;
            if (isInside(currentMiningPos, minX, minY, minZ, maxX, maxY, maxZ)
                    && isTargetMineable(level, currentMiningPos)) {
                vis = findVisibleAimPoint(level, player, currentMiningPos, false);
            }
            if (vis != null) {
                currentAimPoint = vis;
                cachedWalkTarget = null;
                mineOrApproach(client, player, level, currentMiningPos, currentAimPoint);
                return;
            }
            currentMiningPos = null;
            currentAimPoint = null;
            approachStuckTicks = 0;
            releaseAttackKey(client);
        }

        TargetCandidate candidate = findBestVisibleInSelection(player, level, minX, minY, minZ, maxX, maxY, maxZ);
        if (candidate != null) {
            setActiveTarget(player, candidate.pos, candidate.aimPoint);
            cachedWalkTarget = null;
            mineOrApproach(client, player, level, currentMiningPos, currentAimPoint);
            return;
        }

        releaseAttackKey(client);
        if (!autoWalkEnabled) {
            releaseMoveKeys(client);
            return;
        }

        if (cachedWalkTarget == null
                || !isInside(cachedWalkTarget, minX, minY, minZ, maxX, maxY, maxZ)
                || !isTargetMineable(level, cachedWalkTarget)) {
            if (walkSearchCooldown > 0) {
                walkSearchCooldown--;
                return;
            }
            cachedWalkTarget = findNearestSelectionBlock(player, level, minX, minY, minZ, maxX, maxY, maxZ, 24);
            if (cachedWalkTarget == null) {
                cachedWalkTarget = findNearestSelectionBlock(player, level, minX, minY, minZ, maxX, maxY, maxZ, 64);
            }
            walkSearchCooldown = 6;
        }

        if (cachedWalkTarget == null) {
            chat(player, "§e[AutoMine] §aĐã đào xong toàn bộ vùng chọn!");
            stopAutoMine(client, false);
            return;
        }

        BlockPos obstacle = findBlockingObstacle(player, level, cachedWalkTarget);
        if (obstacle != null && isInside(obstacle, minX, minY, minZ, maxX, maxY, maxZ)
                && isMineableBasic(level, obstacle)) {
            Vec3 vis = findVisibleAimPoint(level, player, obstacle, true);
            if (vis != null) {
                setActiveTarget(player, obstacle, vis);
                mineOrApproach(client, player, level, currentMiningPos, currentAimPoint);
                return;
            }
        }

        walkTowardLegit(client, player, level, cachedWalkTarget, false);
    }

    // ==================== CHẾ ĐỘ ĐÀO HẦM (1x1 / 2x2 / 3x3) ====================

    private void tickTunnelMine(Minecraft client, LocalPlayer player, ClientLevel level) {
        BlockPos feet = player.blockPosition();
        Direction right = tunnelDir.getClockWise();
        int startOffset = -(mineWidth - 1) / 2;

        if (currentMiningPos != null) {
            Vec3 vis = isTargetMineable(level, currentMiningPos)
                    ? findVisibleAimPoint(level, player, currentMiningPos, false)
                    : null;
            if (vis != null) {
                currentAimPoint = vis;
                mineOrApproach(client, player, level, currentMiningPos, currentAimPoint);
                return;
            }
            currentMiningPos = null;
            currentAimPoint = null;
            approachStuckTicks = 0;
            releaseAttackKey(client);
        }

        BlockPos anchor = getTunnelAnchor(feet);
        for (int dist = 0; dist <= TUNNEL_LOOKAHEAD; dist++) {
            for (int yOff = mineHeight - 1; yOff >= 0; yOff--) {
                for (int w = 0; w < mineWidth; w++) {
                    int lat = startOffset + w;
                    BlockPos pos = anchor
                            .relative(tunnelDir, dist)
                            .relative(right, lat)
                            .offset(0, yOff, 0);

                    if (!isTargetMineable(level, pos)) {
                        continue;
                    }
                    Vec3 vis = findVisibleAimPoint(level, player, pos, true);
                    if (vis != null) {
                        setActiveTarget(player, pos, vis);
                        mineOrApproach(client, player, level, currentMiningPos, currentAimPoint);
                        return;
                    }
                }
            }
        }

        releaseAttackKey(client);

        if (!autoWalkEnabled || mineHeight < 2) {
            releaseMoveKeys(client);
            return;
        }

        BlockPos nextStep = getTunnelAnchor(feet).relative(tunnelDir, 2);
        walkTowardLegit(client, player, level, nextStep, false);
    }

    private BlockPos getTunnelAnchor(BlockPos feet) {
        if (tunnelDir.getAxis() == Direction.Axis.Z) {
            return new BlockPos(tunnelCenterAxis, tunnelBaseY, feet.getZ());
        } else {
            return new BlockPos(feet.getX(), tunnelBaseY, tunnelCenterAxis);
        }
    }

    // ==================== TIẾN SÁT BLOCK + ĐÀO CHUẨN LEGIT ====================

    private void mineOrApproach(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            BlockPos target,
            Vec3 aimPoint
    ) {
        double dx = (target.getX() + 0.5) - player.getX();
        double dz = (target.getZ() + 0.5) - player.getZ();
        double horizDist = Math.sqrt(dx * dx + dz * dz);

        if (autoWalkEnabled
                && horizDist > approachDistance
                && approachStuckTicks < 12
                && canStepToward(player, level, target)) {
            releaseAttackKey(client);
            walkTowardLegit(client, player, level, target, true);
            return;
        }

        releaseMoveKeys(client);
        aimAndMineLegit(client, player, level, target, aimPoint);
    }

    private void aimAndMineLegit(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            BlockPos target,
            Vec3 aimPoint
    ) {
        BlockState state = level.getBlockState(target);

        ToolChoice choice = selectBestSafeTool(player, state);
        if (choice == ToolChoice.ABORT_LOW_DURABILITY) {
            chat(player, "§c[AutoMine] Cúp/dụng cụ sắp hỏng (≤ " + MIN_TOOL_DURABILITY + " độ bền) — đã tự dừng để bảo vệ!");
            stopAutoMine(client, false);
            return;
        }
        if (choice == ToolChoice.SWITCHED) {
            releaseAttackKey(client);
            toolSwitchCooldown = 2 + random.nextInt(3);
            return;
        }

        rotateSmoothlyToward(client, player, aimPoint);

        if (client.hitResult instanceof BlockHitResult bhr
                && bhr.getType() == HitResult.Type.BLOCK
                && bhr.getBlockPos().equals(target)) {
            client.options.keyAttack.setDown(true);
            holdingAttackKey = true;
        } else {
            releaseAttackKey(client);
        }
    }

    private void rotateSmoothlyToward(Minecraft client, LocalPlayer player, Vec3 target) {
        Vec3 eye = player.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);

        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float targetPitch = (float) Mth.clamp(-Math.toDegrees(Math.atan2(dy, horiz)), -89.5, 89.5);

        float diffYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
        float diffPitch = targetPitch - player.getXRot();

        float maxStep = 14.0f + random.nextFloat() * 9.0f;
        float stepYaw = Mth.clamp(diffYaw, -maxStep, maxStep);
        float stepPitch = Mth.clamp(diffPitch, -maxStep, maxStep);

        double sens = client.options.sensitivity().get() * 0.6 + 0.2;
        double gcd = sens * sens * sens * 1.2;
        if (gcd > 1.0e-5) {
            stepYaw = (float) (Math.round(stepYaw / gcd) * gcd);
            stepPitch = (float) (Math.round(stepPitch / gcd) * gcd);
        }

        player.setYRot(player.getYRot() + stepYaw);
        player.setXRot(Mth.clamp(player.getXRot() + stepPitch, -90.0f, 90.0f));
    }

    private Vec3 findVisibleAimPoint(ClientLevel level, LocalPlayer player, BlockPos pos, boolean allowJitter) {
        Vec3 eye = player.getEyePosition();
        double cx = pos.getX() + 0.5;
        double cy = pos.getY() + 0.5;
        double cz = pos.getZ() + 0.5;

        if (eye.distanceToSqr(cx, cy, cz) > (MINE_REACH + 0.9) * (MINE_REACH + 0.9)) {
            return null;
        }

        Vec3[] candidates = new Vec3[] {
                new Vec3(cx, cy, cz),
                new Vec3(cx, pos.getY() + 0.85, cz),
                new Vec3(cx, pos.getY() + 0.15, cz),
                new Vec3(pos.getX() + 0.85, cy, cz),
                new Vec3(pos.getX() + 0.15, cy, cz),
                new Vec3(cx, cy, pos.getZ() + 0.85),
                new Vec3(cx, cy, pos.getZ() + 0.15)
        };

        for (Vec3 pt : candidates) {
            if (isPointVisibleOnBlock(level, player, eye, pt, pos)) {
                if (allowJitter) {
                    Vec3 jittered = new Vec3(
                            Mth.clamp(pt.x + (random.nextDouble() - 0.5) * 0.14, pos.getX() + 0.15, pos.getX() + 0.85),
                            Mth.clamp(pt.y + (random.nextDouble() - 0.5) * 0.14, pos.getY() + 0.15, pos.getY() + 0.85),
                            Mth.clamp(pt.z + (random.nextDouble() - 0.5) * 0.14, pos.getZ() + 0.15, pos.getZ() + 0.85)
                    );
                    if (isPointVisibleOnBlock(level, player, eye, jittered, pos)) {
                        return jittered;
                    }
                }
                return pt;
            }
        }
        return null;
    }

    private boolean isPointVisibleOnBlock(ClientLevel level, LocalPlayer player, Vec3 eye, Vec3 pt, BlockPos pos) {
        BlockHitResult hit = level.clip(new ClipContext(
                eye, pt, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player
        ));
        return hit.getType() == HitResult.Type.BLOCK
                && hit.getBlockPos().equals(pos)
                && eye.distanceToSqr(hit.getLocation()) <= MINE_REACH_SQ;
    }

    // ==================== DI CHUYỂN AN TOÀN ====================

    private boolean canStepToward(LocalPlayer player, ClientLevel level, BlockPos target) {
        double dx = (target.getX() + 0.5) - player.getX();
        double dz = (target.getZ() + 0.5) - player.getZ();
        if (dx * dx + dz * dz < 0.36) {
            return false;
        }

        Direction stepDir = horizontalDirectionToward(dx, dz);
        BlockPos frontFeet = player.blockPosition().relative(stepDir);
        BlockPos frontHead = frontFeet.above();

        if (frontFeet.equals(target) || frontHead.equals(target)) {
            return false;
        }

        if (isLava(level, frontFeet) || isLava(level, frontHead) || isLava(level, frontFeet.below())) {
            return false;
        }
        if (isDeepHole(level, frontFeet)) {
            return false;
        }

        if (isPassable(level, frontFeet) && isPassable(level, frontHead)) {
            return true;
        }

        return !isPassable(level, frontFeet)
                && isPassable(level, frontHead)
                && isPassable(level, frontHead.above())
                && isPassable(level, player.blockPosition().above(2));
    }

    private void walkTowardLegit(
            Minecraft client,
            LocalPlayer player,
            ClientLevel level,
            BlockPos target,
            boolean isApproachingMineTarget
    ) {
        double dx = (target.getX() + 0.5) - player.getX();
        double dz = (target.getZ() + 0.5) - player.getZ();
        if (dx * dx + dz * dz < 0.36) {
            releaseMoveKeys(client);
            return;
        }

        double lookY = isApproachingMineTarget
                ? Mth.clamp(target.getY() + 0.5, player.getEyeY() - 1.2, player.getEyeY() + 1.0)
                : player.getEyeY() - 0.15;
        Vec3 walkLook = new Vec3(target.getX() + 0.5, lookY, target.getZ() + 0.5);
        rotateSmoothlyToward(client, player, walkLook);

        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float angleDiff = Math.abs(Mth.wrapDegrees(targetYaw - player.getYRot()));

        if (angleDiff > 35.0f) {
            releaseMoveKeys(client);
            return;
        }

        Direction moveDir = horizontalDirectionToward(dx, dz);
        BlockPos frontFeet = player.blockPosition().relative(moveDir);

        if (isLava(level, frontFeet) || isLava(level, frontFeet.above()) || isLava(level, frontFeet.below())) {
            if (isApproachingMineTarget) {
                approachStuckTicks = 12;
                releaseMoveKeys(client);
            } else {
                chat(player, "§c[AutoMine] Phát hiện dung nham phía trước — đã tự dừng!");
                stopAutoMine(client, false);
            }
            return;
        }

        if (isDeepHole(level, frontFeet)) {
            if (isApproachingMineTarget) {
                approachStuckTicks = 12;
                releaseMoveKeys(client);
            } else {
                chat(player, "§c[AutoMine] Phát hiện hố sâu phía trước — đã tự dừng!");
                stopAutoMine(client, false);
            }
            return;
        }

        if (player.position().distanceToSqr(lastPlayerPos) < 0.0004) {
            if (isApproachingMineTarget) {
                approachStuckTicks++;
                if (approachStuckTicks >= 12) {
                    releaseMoveKeys(client);
                    return;
                }
            } else {
                stuckTicks++;
                if (stuckTicks > 30) {
                    stuckTicks = 0;
                    cachedWalkTarget = null;
                    releaseMoveKeys(client);
                    return;
                }
            }
        } else {
            stuckTicks = 0;
            approachStuckTicks = 0;
        }
        lastPlayerPos = player.position();

        client.options.keyUp.setDown(true);
        boolean needJump = !isPassable(level, frontFeet)
                && isPassable(level, frontFeet.above())
                && isPassable(level, frontFeet.above(2));
        client.options.keyJump.setDown(needJump);
        holdingMoveKeys = true;
    }

    private Direction horizontalDirectionToward(double dx, double dz) {
        if (Math.abs(dx) >= Math.abs(dz)) {
            return dx >= 0 ? Direction.EAST : Direction.WEST;
        } else {
            return dz >= 0 ? Direction.SOUTH : Direction.NORTH;
        }
    }

    private boolean isDeepHole(ClientLevel level, BlockPos frontFeet) {
        return isPassable(level, frontFeet)
                && isPassable(level, frontFeet.below())
                && isPassable(level, frontFeet.below(2))
                && isPassable(level, frontFeet.below(3));
    }

    private BlockPos findBlockingObstacle(LocalPlayer player, ClientLevel level, BlockPos target) {
        double dx = (target.getX() + 0.5) - player.getX();
        double dz = (target.getZ() + 0.5) - player.getZ();
        Direction dir = horizontalDirectionToward(dx, dz);

        BlockPos frontFeet = player.blockPosition().relative(dir);
        BlockPos frontHead = frontFeet.above();
        if (!isPassable(level, frontHead)) {
            return frontHead;
        }
        if (!isPassable(level, frontFeet) && !isPassable(level, frontHead.above())) {
            return frontFeet;
        }
        return null;
    }

    // ==================== CHỌN CÔNG CỤ & BẢO VỆ ĐỘ BỀN ====================

    private enum ToolChoice {
        KEPT,
        SWITCHED,
        ABORT_LOW_DURABILITY
    }

    private ToolChoice selectBestSafeTool(LocalPlayer player, BlockState targetState) {
        int currentSlot = player.getInventory().selected;
        int bestSlot = -1;
        float bestScore = -1.0f;
        boolean foundDamagedCorrectTool = false;

        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (!isToolSafe(stack)) {
                if (stack.isCorrectToolForDrops(targetState)) {
                    foundDamagedCorrectTool = true;
                }
                continue;
            }
            float score = getToolScore(stack, targetState);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }

        if (foundDamagedCorrectTool && targetState.requiresCorrectToolForDrops()) {
            ItemStack chosen = (bestSlot != -1) ? player.getInventory().getItem(bestSlot) : ItemStack.EMPTY;
            if (!chosen.isCorrectToolForDrops(targetState)) {
                return ToolChoice.ABORT_LOW_DURABILITY;
            }
        }

        if (bestSlot == -1) {
            return ToolChoice.ABORT_LOW_DURABILITY;
        }

        if (bestSlot != currentSlot) {
            player.getInventory().selected = bestSlot;
            return ToolChoice.SWITCHED;
        }
        return ToolChoice.KEPT;
    }

    private boolean isToolSafe(ItemStack stack) {
        if (stack.isEmpty() || !stack.isDamageableItem()) {
            return true;
        }
        return (stack.getMaxDamage() - stack.getDamageValue()) > MIN_TOOL_DURABILITY;
    }

    private float getToolScore(ItemStack stack, BlockState state) {
        float speed = stack.getDestroySpeed(state);
        if (stack.isCorrectToolForDrops(state)) {
            speed += 5.0f;
        }
        return speed;
    }

    // ==================== TÌM KIẾM BLOCK ====================

    private record TargetCandidate(BlockPos pos, Vec3 aimPoint) {}

    private TargetCandidate findBestVisibleInSelection(
            LocalPlayer player,
            ClientLevel level,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ
    ) {
        BlockPos feet = player.blockPosition();
        int sx1 = Math.max(minX, feet.getX() - 4);
        int sx2 = Math.min(maxX, feet.getX() + 4);
        int sy1 = Math.max(minY, feet.getY() - 3);
        int sy2 = Math.min(maxY, feet.getY() + 5);
        int sz1 = Math.max(minZ, feet.getZ() - 4);
        int sz2 = Math.min(maxZ, feet.getZ() + 4);

        Vec3 eye = player.getEyePosition();
        TargetCandidate best = null;
        double bestDistSq = Double.MAX_VALUE;
        int bestY = Integer.MIN_VALUE;

        for (int y = sy2; y >= sy1; y--) {
            if (best != null && y < bestY) {
                break;
            }
            for (int x = sx1; x <= sx2; x++) {
                for (int z = sz1; z <= sz2; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!isTargetMineable(level, pos)) {
                        continue;
                    }
                    Vec3 vis = findVisibleAimPoint(level, player, pos, true);
                    if (vis == null) {
                        continue;
                    }
                    double d = eye.distanceToSqr(vis);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = new TargetCandidate(pos, vis);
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
            int maxX, int maxY, int maxZ,
            int radius
    ) {
        BlockPos feet = player.blockPosition();
        int sx1 = Math.max(minX, feet.getX() - radius);
        int sx2 = Math.min(maxX, feet.getX() + radius);
        int sy1 = Math.max(minY, feet.getY() - Math.min(radius, 16));
        int sy2 = Math.min(maxY, feet.getY() + Math.min(radius, 16));
        int sz1 = Math.max(minZ, feet.getZ() - radius);
        int sz2 = Math.min(maxZ, feet.getZ() + radius);

        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int y = sy2; y >= sy1; y--) {
            for (int x = sx1; x <= sx2; x++) {
                for (int z = sz1; z <= sz2; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!isTargetMineable(level, pos)) {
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

    private boolean isTargetMineable(ClientLevel level, BlockPos pos) {
        if (!isMineableBasic(level, pos)) {
            return false;
        }
        if (hasAdjacentLava(level, pos)) {
            return false;
        }
        if (blockFilter != null) {
            String path = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).getPath();
            return path.contains(blockFilter);
        }
        return true;
    }

    private boolean isMineableBasic(ClientLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir() || !state.getFluidState().isEmpty()) {
            return false;
        }
        return state.getDestroySpeed(level, pos) >= 0.0f;
    }

    private boolean hasAdjacentLava(ClientLevel level, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            if (dir == Direction.DOWN) continue;
            if (isLava(level, pos.relative(dir))) {
                return true;
            }
        }
        return false;
    }

    private boolean isLava(ClientLevel level, BlockPos pos) {
        return level.getBlockState(pos).getFluidState().is(FluidTags.LAVA);
    }

    private boolean isPassable(ClientLevel level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
    }

    private boolean isInside(BlockPos pos, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return pos.getX() >= minX && pos.getX() <= maxX
                && pos.getY() >= minY && pos.getY() <= maxY
                && pos.getZ() >= minZ && pos.getZ() <= maxZ;
    }

    // ==================== VẼ KHUNG 3D & HUD ====================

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

        if (!autoMineEnabled && selPos1 == null && selPos2 == null && blockFilter == null) {
            return;
        }

        List<String> lines = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();

        String modeText = hasSelection() ? "SEL" : (mineWidth + "x" + mineHeight);
        String stateText = isEating ? "EATING" : (autoMineEnabled ? "ON" : "OFF");
        lines.add(String.format(Locale.ROOT,
                "AutoMine v2.2 [M]: %s (%s | Dist %.1f)",
                stateText, modeText, approachDistance));
        colors.add(isEating ? 0xFFFFAA00 : (autoMineEnabled ? 0xFFFFFF55 : 0xFFAAAAAA));

        String eatText = autoEatEnabled ? ("ON(≤" + eatThreshold + ")") : "OFF";
        String safeText = autoLeaveEnabled ? String.format(Locale.ROOT, "ON(%.0fm)", safeRadius) : "OFF";
        lines.add("Eat: " + eatText + " | SafeOut: " + safeText);
        colors.add(0xFF55FFFF);

        if (hasSelection()) {
            int dx = Math.abs(selPos2.getX() - selPos1.getX()) + 1;
            int dy = Math.abs(selPos2.getY() - selPos1.getY()) + 1;
            int dz = Math.abs(selPos2.getZ() - selPos1.getZ()) + 1;
            lines.add("Region: " + dx + "x" + dy + "x" + dz + " | Walk: " + (autoWalkEnabled ? "ON" : "OFF"));
            colors.add(0xFF55FF55);
        }

        if (blockFilter != null) {
            lines.add("Filter: " + blockFilter);
            colors.add(0xFF55FFFF);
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
