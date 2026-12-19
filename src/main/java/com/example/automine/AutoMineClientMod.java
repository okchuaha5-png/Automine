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
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Random;
import java.util.Set;

public class AutoMineClientMod implements ClientModInitializer {
    private static final double MINE_REACH = 4.0;
    private static final double MINE_REACH_SQ = MINE_REACH * MINE_REACH;
    private static final int TUNNEL_LOOKAHEAD = 3;
    private static final int MIN_TOOL_DURABILITY = 15;
    private static final double TELEPORT_DETECT_SQ = 6.0 * 6.0;

    private static final int[][] SIZE_PRESETS = {
            {1, 1}, {1, 2}, {2, 2}, {2, 3}, {3, 3}
    };
    private static final double[] DIST_PRESETS = {1.2, 1.6, 2.0, 2.5, 3.0};
    private static final int[] EAT_PRESETS = {10, 12, 14, 16, 18};
    private static final double[] SAFE_PRESETS = {16.0, 32.0, 48.0, 64.0, 96.0};
    private static final int[] HP_PRESETS = {6, 8, 10, 12};

    private static final Set<Item> TRASH_ITEMS = Set.of(
            Items.COBBLESTONE,
            Items.COBBLED_DEEPSLATE,
            Items.DIRT,
            Items.GRAVEL,
            Items.NETHERRACK,
            Items.TUFF,
            Items.ANDESITE,
            Items.DIORITE,
            Items.GRANITE,
            Items.DEEPSLATE,
            Items.BLACKSTONE,
            Items.BASALT,
            Items.SANDSTONE
    );

    private final Random random = new Random();
    private Path configPath;

    // Phím tắt
    private KeyMapping toggleAutoMineKey;
    private KeyMapping openMenuKey;

    // Trạng thái chạy & phím đang giữ
    private boolean autoMineEnabled = false;
    private boolean openMenuNextTick = false;
    private boolean holdingMoveKeys = false;
    private boolean holdingAttackKey = false;
    private boolean holdingUseKey = false;

    // Cài đặt (lưu ra file config/automine.properties)
    private boolean autoWalkEnabled = true;
    private boolean approachEnabled = true;
    private double approachDistance = 1.6;
    private int mineWidth = 1;
    private int mineHeight = 1;
    private String blockFilter = null;

    private boolean autoEatEnabled = true;
    private int eatThreshold = 14;

    private boolean autoLeaveEnabled = true;
    private double safeRadius = 48.0;
    private boolean lowHpLeaveEnabled = true;
    private int lowHpThreshold = 8;

    private boolean autoSwapToolEnabled = true;
    private boolean autoDropTrashEnabled = false;
    private boolean humanizeEnabled = true;
    private boolean showHud = true;

    private final Set<String> friendNames = new HashSet<>();

    // Trạng thái vùng chọn (:sel 1 / :sel 2)
    private BlockPos selPos1 = null;
    private BlockPos selPos2 = null;

    // Trạng thái runtime Auto-Eat / Auto-Drop / An toàn
    private boolean isEating = false;
    private int preEatSlot = 0;
    private int eatTicks = 0;
    private int noFoodWarnCooldown = 0;
    private int trashDropCooldown = 0;
    private Vec3 lastSafetyPos = null;

    // Trạng thái hầm & mục tiêu đào
    private Direction tunnelDir = Direction.NORTH;
    private int tunnelBaseY = 0;
    private int tunnelCenterAxis = 0;

    private BlockPos currentMiningPos = null;
    private Vec3 currentAimPoint = null;
    private BlockPos cachedWalkTarget = null;
    private int walkSearchCooldown = 0;
    private int toolSwitchCooldown = 0;
    private int postBreakPauseTicks = 0;
    private int stuckTicks = 0;
    private int approachStuckTicks = 0;
    private Vec3 lastPlayerPos = Vec3.ZERO;

    @Override
    public void onInitializeClient() {
        configPath = FabricLoader.getInstance().getConfigDir().resolve("automine.properties");
        loadConfig();

        toggleAutoMineKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.automine.toggle",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_M,
                "category.automine"
        ));

        openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.automine.menu",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT_SHIFT,
                "category.automine"
        ));

        ClientSendMessageEvents.ALLOW_CHAT.register(this::onAllowChat);
        ClientTickEvents.START_CLIENT_TICK.register(this::onStartClientTick);
        HudRenderCallback.EVENT.register(this::onHudRender);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(this::onWorldRender);
    }

    // ==================== LƯU / TẢI CÀI ĐẶT ====================

    private void loadConfig() {
        if (configPath == null || !Files.exists(configPath)) {
            return;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(configPath)) {
            p.load(in);
            autoWalkEnabled = Boolean.parseBoolean(p.getProperty("autoWalk", "true"));
            approachEnabled = Boolean.parseBoolean(p.getProperty("approach", "true"));
            approachDistance = Mth.clamp(parseDouble(p.getProperty("dist"), 1.6), 1.0, 4.0);
            mineWidth = Mth.clamp(parseInt(p.getProperty("mineWidth"), 1), 1, 5);
            mineHeight = Mth.clamp(parseInt(p.getProperty("mineHeight"), 1), 1, 5);

            String f = p.getProperty("filter", "").trim();
            blockFilter = f.isEmpty() ? null : f.toLowerCase(Locale.ROOT);

            autoEatEnabled = Boolean.parseBoolean(p.getProperty("autoEat", "true"));
            eatThreshold = Mth.clamp(parseInt(p.getProperty("eatThreshold"), 14), 4, 19);

            autoLeaveEnabled = Boolean.parseBoolean(p.getProperty("autoLeave", "true"));
            safeRadius = Mth.clamp(parseDouble(p.getProperty("safeRadius"), 48.0), 8.0, 128.0);
            lowHpLeaveEnabled = Boolean.parseBoolean(p.getProperty("lowHpLeave", "true"));
            lowHpThreshold = Mth.clamp(parseInt(p.getProperty("lowHpThreshold"), 8), 2, 18);

            autoSwapToolEnabled = Boolean.parseBoolean(p.getProperty("autoSwapTool", "true"));
            autoDropTrashEnabled = Boolean.parseBoolean(p.getProperty("autoDropTrash", "false"));
            humanizeEnabled = Boolean.parseBoolean(p.getProperty("humanize", "true"));
            showHud = Boolean.parseBoolean(p.getProperty("showHud", "true"));

            friendNames.clear();
            String friends = p.getProperty("friends", "").trim();
            if (!friends.isEmpty()) {
                for (String name : friends.split(",")) {
                    String clean = name.trim().toLowerCase(Locale.ROOT);
                    if (!clean.isEmpty()) {
                        friendNames.add(clean);
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void saveConfig() {
        if (configPath == null) {
            return;
        }
        Properties p = new Properties();
        p.setProperty("autoWalk", String.valueOf(autoWalkEnabled));
        p.setProperty("approach", String.valueOf(approachEnabled));
        p.setProperty("dist", String.format(Locale.ROOT, "%.1f", approachDistance));
        p.setProperty("mineWidth", String.valueOf(mineWidth));
        p.setProperty("mineHeight", String.valueOf(mineHeight));
        p.setProperty("filter", blockFilter == null ? "" : blockFilter);

        p.setProperty("autoEat", String.valueOf(autoEatEnabled));
        p.setProperty("eatThreshold", String.valueOf(eatThreshold));

        p.setProperty("autoLeave", String.valueOf(autoLeaveEnabled));
        p.setProperty("safeRadius", String.format(Locale.ROOT, "%.0f", safeRadius));
        p.setProperty("lowHpLeave", String.valueOf(lowHpLeaveEnabled));
        p.setProperty("lowHpThreshold", String.valueOf(lowHpThreshold));

        p.setProperty("autoSwapTool", String.valueOf(autoSwapToolEnabled));
        p.setProperty("autoDropTrash", String.valueOf(autoDropTrashEnabled));
        p.setProperty("humanize", String.valueOf(humanizeEnabled));
        p.setProperty("showHud", String.valueOf(showHud));
        p.setProperty("friends", String.join(",", friendNames));

        try {
            Files.createDirectories(configPath.getParent());
            try (OutputStream out = Files.newOutputStream(configPath)) {
                p.store(out, "AutoMine v3.0 Config");
            }
        } catch (IOException ignored) {
        }
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double parseDouble(String s, double def) {
        if (s == null) return def;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ==================== LỆNH CHAT (GIỮ :sel 1, :sel 2 & :menu) ====================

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
            case "menu", "gui", "ui" -> openMenuNextTick = true;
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
                saveConfig();
                chat(player, "§e[AutoMine] §fTự bước tới: " + (autoWalkEnabled ? "§aBẬT" : "§cTẮT"));
            }
            case "help" -> sendHelp(player);
            default -> chat(player, "§c[AutoMine] Không rõ lệnh ':" + cmd + "'. Bấm §eRight Shift§c hoặc gõ §e:menu§c để mở menu.");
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
            chat(player, "§e[AutoMine] §fKích thước hiện tại: §b" + mineWidth + "x" + mineHeight);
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
        saveConfig();
        chat(player, "§e[AutoMine] §fĐã chỉnh kích thước thành §b" + mineWidth + "x" + mineHeight + "§f.");
    }

    private void handleDistCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            approachEnabled = !approachEnabled;
            saveConfig();
            chat(player, "§e[AutoMine] §fĐi sát block: " + (approachEnabled ? "§aBẬT" : "§cTẮT")
                    + String.format(Locale.ROOT, " §7(%.1f ô)", approachDistance));
            return;
        }
        if (parts[1].equals("on")) {
            approachEnabled = true;
            saveConfig();
            chat(player, "§e[AutoMine] §fĐi sát block: §aBẬT");
            return;
        }
        if (parts[1].equals("off")) {
            approachEnabled = false;
            saveConfig();
            chat(player, "§e[AutoMine] §fĐi sát block: §cTẮT");
            return;
        }
        try {
            double val = Double.parseDouble(parts[1]);
            if (val < 1.0 || val > 4.0) {
                chat(player, "§c[AutoMine] Nhập khoảng cách từ §e1.0§c đến §e4.0§c.");
                return;
            }
            approachDistance = val;
            approachEnabled = true;
            saveConfig();
            chat(player, String.format(Locale.ROOT,
                    "§e[AutoMine] §fĐã chỉnh khoảng cách đứng đào thành §b%.1f§f ô.", approachDistance));
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Dùng: §e:dist on/off§c hoặc §e:dist 1.6");
        }
    }

    private void handleFilterCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2 || parts[1].equals("clear") || parts[1].equals("off") || parts[1].equals("all")) {
            blockFilter = null;
            saveConfig();
            chat(player, "§e[AutoMine] §fĐã tắt bộ lọc (đào tất cả block).");
            return;
        }
        blockFilter = parts[1];
        saveConfig();
        chat(player, "§e[AutoMine] §fChỉ đào block có tên chứa: §b" + blockFilter);
    }

    private void handleEatCommand(Minecraft client, LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            autoEatEnabled = !autoEatEnabled;
            if (!autoEatEnabled) {
                isEating = false;
                releaseUseKey(client);
            }
            saveConfig();
            chat(player, "§e[AutoMine] §fTự ăn khi đói: " + (autoEatEnabled ? "§aBẬT" : "§cTẮT")
                    + " §7(≤ " + eatThreshold + "/20)");
            return;
        }
        if (parts[1].equals("on")) {
            autoEatEnabled = true;
            saveConfig();
            chat(player, "§e[AutoMine] §fTự ăn khi đói: §aBẬT");
            return;
        }
        if (parts[1].equals("off")) {
            autoEatEnabled = false;
            isEating = false;
            releaseUseKey(client);
            saveConfig();
            chat(player, "§e[AutoMine] §fTự ăn khi đói: §cTẮT");
            return;
        }
        try {
            int level = Integer.parseInt(parts[1]);
            if (level < 4 || level > 19) {
                chat(player, "§c[AutoMine] Ngưỡng đói hợp lệ từ §e4§c đến §e19§c.");
                return;
            }
            eatThreshold = level;
            autoEatEnabled = true;
            saveConfig();
            chat(player, "§e[AutoMine] §fĐã bật tự ăn khi thanh đói ≤ §b" + eatThreshold + "/20§f.");
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Dùng: §e:eat on/off§c hoặc §e:eat 14");
        }
    }

    private void handleSafeCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            autoLeaveEnabled = !autoLeaveEnabled;
            saveConfig();
            chat(player, "§e[AutoMine] §fTự out khi gặp người/staff: "
                    + (autoLeaveEnabled ? "§aBẬT" : "§cTẮT")
                    + String.format(Locale.ROOT, " §7(%.0f ô)", safeRadius));
            return;
        }
        if (parts[1].equals("on")) {
            autoLeaveEnabled = true;
            saveConfig();
            chat(player, "§e[AutoMine] §fTự out: §aBẬT");
            return;
        }
        if (parts[1].equals("off")) {
            autoLeaveEnabled = false;
            saveConfig();
            chat(player, "§e[AutoMine] §fTự out: §cTẮT");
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
            saveConfig();
            chat(player, String.format(Locale.ROOT,
                    "§e[AutoMine] §fĐã bật tự out trong bán kính §b%.0f§f ô.", safeRadius));
        } catch (NumberFormatException e) {
            chat(player, "§c[AutoMine] Dùng: §e:safe on/off§c hoặc §e:safe 48");
        }
    }

    private void handleFriendCommand(LocalPlayer player, String[] parts) {
        if (parts.length < 2) {
            if (friendNames.isEmpty()) {
                chat(player, "§e[AutoMine] §fDanh sách bạn bè trống. Dùng: §a:friend <tên>");
            } else {
                chat(player, "§e[AutoMine] §fBạn bè: §b" + String.join(", ", friendNames));
            }
            return;
        }
        if (parts[1].equals("clear") || parts[1].equals("reset")) {
            friendNames.clear();
            saveConfig();
            chat(player, "§e[AutoMine] §fĐã xóa toàn bộ danh sách bạn bè.");
            return;
        }
        String name = parts[1];
        if (friendNames.contains(name)) {
            friendNames.remove(name);
            chat(player, "§e[AutoMine] §fĐã xóa §c" + name + " §fkhỏi bạn bè.");
        } else {
            friendNames.add(name);
            chat(player, "§e[AutoMine] §fĐã thêm §a" + name + " §fvào bạn bè.");
        }
        saveConfig();
    }

    private void reportSelectionSummary(LocalPlayer player) {
        if (hasSelection()) {
            int dx = Math.abs(selPos2.getX() - selPos1.getX()) + 1;
            int dy = Math.abs(selPos2.getY() - selPos1.getY()) + 1;
            int dz = Math.abs(selPos2.getZ() - selPos1.getZ()) + 1;
            long total = (long) dx * dy * dz;
            chat(player, "§e[AutoMine] §fVùng chọn: §b" + dx + "x" + dy + "x" + dz
                    + " §7(" + total + " ô) §f— Bấm §aM§f hoặc mở menu §aRight Shift§f.");
        }
    }

    private void sendHelp(LocalPlayer player) {
        chat(player, "§e=== AutoMine v3.0 ===");
        chat(player, "§aPhím Right Shift §7(hoặc :menu) §f— Mở menu nút bấm");
        chat(player, "§aPhím M §7(hoặc :mine) §f— Bật / tắt tự đào");
        chat(player, "§a:sel 1 §7/ §a:sel 2 §7/ §a:sel clear §f— Chọn vùng đào");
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
        if (openMenuNextTick && client.screen == null) {
            openMenuNextTick = false;
            client.setScreen(new AutoMineScreen());
        }

        while (openMenuKey.consumeClick()) {
            if (client.screen == null) {
                client.setScreen(new AutoMineScreen());
            }
        }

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
        postBreakPauseTicks = 0;
        stuckTicks = 0;
        approachStuckTicks = 0;
        isEating = false;
        eatTicks = 0;
        noFoodWarnCooldown = 0;
        trashDropCooldown = 0;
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

        // 1. Ưu tiên cao nhất: kiểm tra an toàn (máu thấp / người chơi / staff / dịch chuyển)
        if (checkAndLeaveIfUnsafe(client, player, level)) {
            return;
        }

        // Dừng tạm khi đang mở menu / chat / túi đồ
        if (client.screen != null) {
            releaseMoveKeys(client);
            releaseAttackKey(client);
            releaseUseKey(client);
            return;
        }

        if (noFoodWarnCooldown > 0) noFoodWarnCooldown--;
        if (trashDropCooldown > 0) trashDropCooldown--;

        if (toolSwitchCooldown > 0) {
            toolSwitchCooldown--;
            releaseAttackKey(client);
            return;
        }

        if (postBreakPauseTicks > 0) {
            postBreakPauseTicks--;
            releaseAttackKey(client);
            return;
        }

        // 2. Tự ăn khi đói
        if (autoEatEnabled && handleAutoEat(client, player)) {
            return;
        }

        // 3. Tự vứt rác khi túi gần đầy
        if (autoDropTrashEnabled && handleAutoDropTrash(client, player)) {
            return;
        }

        // 4. Tiếp tục đào
        if (hasSelection()) {
            tickSelectionMine(client, player, level);
        } else {
            tickTunnelMine(client, player, level);
        }
    }

    // ==================== AN TOÀN: NGƯỜI CHƠI / STAFF / MÁU THẤP ====================

    private boolean checkAndLeaveIfUnsafe(Minecraft client, LocalPlayer player, ClientLevel level) {
        // Kiểm tra tụt máu nguy hiểm
        if (lowHpLeaveEnabled && !player.getAbilities().instabuild && player.getHealth() <= lowHpThreshold) {
            emergencyDisconnect(client, String.format(Locale.ROOT,
                    "§c[AutoMine] Đã tự out: Máu tụt nguy hiểm (%.1f / 20)!", player.getHealth()));
            return true;
        }

        if (!autoLeaveEnabled) {
            lastSafetyPos = player.position();
            return false;
        }

        // Kiểm tra bị dịch chuyển đột ngột (> 6 ô trong 1 tick)
        if (lastSafetyPos != null && player.position().distanceToSqr(lastSafetyPos) > TELEPORT_DETECT_SQ) {
            emergencyDisconnect(client, "§c[AutoMine] Đã tự out: Bị dịch chuyển đột ngột (nghi vấn Staff check)!");
            return true;
        }
        lastSafetyPos = player.position();

        // Kiểm tra người chơi khác trong bán kính an toàn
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

    // ==================== TỰ ĂN KHI ĐÓI ====================

    private boolean handleAutoEat(Minecraft client, LocalPlayer player) {
        if (player.getAbilities().instabuild) {
            return false;
        }

        int foodLevel = player.getFoodData().getFoodLevel();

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
                toolSwitchCooldown = humanizeEnabled ? (2 + random.nextInt(3)) : 2;
                return true;
            }

            client.options.keyUse.setDown(true);
            holdingUseKey = true;
            eatTicks++;
            return true;
        }

        if (foodLevel > eatThreshold) {
            return false;
        }

        int foodHotbarSlot = findBestFoodInRange(player, 0, 9);
        if (foodHotbarSlot != -1) {
            releaseAttackKey(client);
            releaseMoveKeys(client);
            preEatSlot = player.getInventory().selected;
            player.getInventory().selected = foodHotbarSlot;
            isEating = true;
            eatTicks = 0;
            toolSwitchCooldown = humanizeEnabled ? (2 + random.nextInt(3)) : 2;
            return true;
        }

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
                toolSwitchCooldown = humanizeEnabled ? (3 + random.nextInt(3)) : 2;
                return true;
            }
        }

        if (noFoodWarnCooldown == 0) {
            chat(player, "§e[AutoMine] §cĐang đói (" + foodLevel + "/20) nhưng không còn đồ ăn trong túi!");
            noFoodWarnCooldown = 600;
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
                && item != Items.SUSPICIOUS_STEW
                && item != Items.CHICKEN;
    }

    private int pickSafeFoodHotbarSlot(LocalPlayer player) {
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getItem(slot).isEmpty()) return slot;
        }
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getItem(slot).getItem() instanceof BlockItem) return slot;
        }
        for (int slot = 0; slot < 9; slot++) {
            if (!player.getInventory().getItem(slot).isDamageableItem()) return slot;
        }
        return 8;
    }

    // ==================== TỰ VỨT RÁC KHI TÚI GẦN ĐẦY ====================

    private boolean handleAutoDropTrash(Minecraft client, LocalPlayer player) {
        if (trashDropCooldown > 0 || player.containerMenu != player.inventoryMenu) {
            return false;
        }
        MultiPlayerGameMode gameMode = client.gameMode;
        if (gameMode == null) {
            return false;
        }

        int emptySlots = 0;
        for (int slot = 0; slot < 36; slot++) {
            if (player.getInventory().getItem(slot).isEmpty()) {
                emptySlots++;
            }
        }
        if (emptySlots > 3) {
            return false;
        }

        // Chỉ vứt rác ở balo (9..35), không động vào hotbar
        for (int slot = 9; slot < 36; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (!stack.isEmpty() && TRASH_ITEMS.contains(stack.getItem())) {
                releaseAttackKey(client);
                gameMode.handleInventoryMouseClick(
                        player.inventoryMenu.containerId,
                        slot,
                        1, // button = 1 -> vứt cả stack
                        ClickType.THROW,
                        player
                );
                trashDropCooldown = 12 + random.nextInt(8);
                toolSwitchCooldown = 2;
                return true;
            }
        }
        trashDropCooldown = 40;
        return false;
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
            onCurrentTargetCleared(client);
            return;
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
            Vec3 vis = findVisibleAimPoint(level, player, obstacle, humanizeEnabled);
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
            onCurrentTargetCleared(client);
            return;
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
                    Vec3 vis = findVisibleAimPoint(level, player, pos, humanizeEnabled);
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

    private void onCurrentTargetCleared(Minecraft client) {
        currentMiningPos = null;
        currentAimPoint = null;
        approachStuckTicks = 0;
        releaseAttackKey(client);
        if (humanizeEnabled) {
            postBreakPauseTicks = 1 + random.nextInt(3);
        }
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
                && approachEnabled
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

        ToolChoice choice = selectBestSafeTool(client, player, state);
        if (choice == ToolChoice.ABORT_LOW_DURABILITY) {
            chat(player, "§c[AutoMine] Hết dụng cụ lành (đều ≤ " + MIN_TOOL_DURABILITY + " độ bền) — đã tự dừng để bảo vệ!");
            stopAutoMine(client, false);
            return;
        }
        if (choice == ToolChoice.SWITCHED) {
            releaseAttackKey(client);
            toolSwitchCooldown = humanizeEnabled ? (2 + random.nextInt(3)) : 2;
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

        float stepYaw;
        float stepPitch;
        if (humanizeEnabled) {
            // Gia tốc đường cong ease-out: xa quay nhanh, gần tâm hãm lại tự nhiên
            float factor = 0.38f + random.nextFloat() * 0.22f;
            float maxStep = 13.0f + random.nextFloat() * 8.0f;
            stepYaw = Mth.clamp(diffYaw * factor, -maxStep, maxStep);
            stepPitch = Mth.clamp(diffPitch * factor, -maxStep, maxStep);
            if (Math.abs(diffYaw) < 2.5f) stepYaw = diffYaw;
            if (Math.abs(diffPitch) < 2.5f) stepPitch = diffPitch;
        } else {
            float maxStep = 18.0f;
            stepYaw = Mth.clamp(diffYaw, -maxStep, maxStep);
            stepPitch = Mth.clamp(diffPitch, -maxStep, maxStep);
        }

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
                            Mth.clamp(pt.x + (random.nextDouble() - 0.5) * 0.16, pos.getX() + 0.15, pos.getX() + 0.85),
                            Mth.clamp(pt.y + (random.nextDouble() - 0.5) * 0.16, pos.getY() + 0.15, pos.getY() + 0.85),
                            Mth.clamp(pt.z + (random.nextDouble() - 0.5) * 0.16, pos.getZ() + 0.15, pos.getZ() + 0.85)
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

    // ==================== CHỌN CÔNG CỤ + TỰ RÚT CÚP TỪ BALO ====================

    private enum ToolChoice {
        KEPT,
        SWITCHED,
        ABORT_LOW_DURABILITY
    }

    private ToolChoice selectBestSafeTool(Minecraft client, LocalPlayer player, BlockState targetState) {
        int currentSlot = player.getInventory().selected;
        int bestSlot = -1;
        float bestScore = -1.0f;
        int damagedCorrectSlot = -1;

        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (!isToolSafe(stack)) {
                if (stack.isCorrectToolForDrops(targetState) && damagedCorrectSlot == -1) {
                    damagedCorrectSlot = slot;
                }
                continue;
            }
            float score = getToolScore(stack, targetState);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }

        boolean hotbarHasHealthyCorrectTool = bestSlot != -1
                && player.getInventory().getItem(bestSlot).isCorrectToolForDrops(targetState);

        // Nếu hotbar có cúp sắp hỏng (hoặc thiếu dụng cụ đúng) -> thử rút cây lành từ balo
        if (!hotbarHasHealthyCorrectTool && autoSwapToolEnabled
                && (damagedCorrectSlot != -1 || targetState.requiresCorrectToolForDrops())) {
            MultiPlayerGameMode gameMode = client.gameMode;
            if (gameMode != null && player.containerMenu == player.inventoryMenu) {
                int bestInvSlot = -1;
                float bestInvScore = -1.0f;
                for (int slot = 9; slot < 36; slot++) {
                    ItemStack stack = player.getInventory().getItem(slot);
                    if (stack.isEmpty() || !isToolSafe(stack) || !stack.isCorrectToolForDrops(targetState)) {
                        continue;
                    }
                    float score = getToolScore(stack, targetState);
                    if (score > bestInvScore) {
                        bestInvScore = score;
                        bestInvSlot = slot;
                    }
                }
                if (bestInvSlot != -1) {
                    int targetHotbarSlot = (damagedCorrectSlot != -1) ? damagedCorrectSlot : pickSafeFoodHotbarSlot(player);
                    gameMode.handleInventoryMouseClick(
                            player.inventoryMenu.containerId,
                            bestInvSlot,
                            targetHotbarSlot,
                            ClickType.SWAP,
                            player
                    );
                    player.getInventory().selected = targetHotbarSlot;
                    chat(player, "§e[AutoMine] §aĐã tự rút dụng cụ mới từ balo xuống hotbar.");
                    return ToolChoice.SWITCHED;
                }
            }
        }

        if (damagedCorrectSlot != -1 && targetState.requiresCorrectToolForDrops() && !hotbarHasHealthyCorrectTool) {
            return ToolChoice.ABORT_LOW_DURABILITY;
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
                    Vec3 vis = findVisibleAimPoint(level, player, pos, humanizeEnabled);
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

    // ==================== MENU GUI (PHÍM RIGHT SHIFT / :menu) ====================

    private class AutoMineScreen extends Screen {
        private static final int PANEL_W = 340;
        private static final int PANEL_H = 228;

        private int panelX;
        private int panelY;
        private EditBox filterBox;
        private EditBox friendBox;

        protected AutoMineScreen() {
            super(Component.literal("AutoMine v3.0"));
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        protected void init() {
            panelX = (this.width - PANEL_W) / 2;
            panelY = (this.height - PANEL_H) / 2;

            int col1 = panelX + 10;
            int col2 = panelX + 174;
            int bw = 156;
            int bh = 18;
            int y = panelY + 22;
            int step = 21;

            Minecraft client = Minecraft.getInstance();

            // Hàng 1: AutoMine ON/OFF | Size
            addRenderableWidget(Button.builder(mineLabel(), btn -> {
                if (autoMineEnabled) {
                    stopAutoMine(client, true);
                    btn.setMessage(mineLabel());
                } else {
                    this.onClose();
                    startAutoMine(client);
                }
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(sizeLabel(), btn -> {
                cycleSize();
                saveConfig();
                btn.setMessage(sizeLabel());
            }).bounds(col2, y, bw, bh).build());

            // Hàng 2: Auto-Walk | Clear :sel
            y += step;
            addRenderableWidget(Button.builder(toggleLabel("Auto-Walk", autoWalkEnabled), btn -> {
                autoWalkEnabled = !autoWalkEnabled;
                if (!autoWalkEnabled) releaseMoveKeys(client);
                saveConfig();
                btn.setMessage(toggleLabel("Auto-Walk", autoWalkEnabled));
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(clearSelLabel(), btn -> {
                selPos1 = null;
                selPos2 = null;
                cachedWalkTarget = null;
                if (client.player != null) {
                    chat(client.player, "§e[AutoMine] §fĐã xóa vùng chọn :sel.");
                }
                btn.setMessage(clearSelLabel());
            }).bounds(col2, y, bw, bh).build());

            // Hàng 3: Approach (Dist bật/tắt) | Dist value
            y += step;
            addRenderableWidget(Button.builder(toggleLabel("Dist (Đi sát)", approachEnabled), btn -> {
                approachEnabled = !approachEnabled;
                saveConfig();
                btn.setMessage(toggleLabel("Dist (Đi sát)", approachEnabled));
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(distValueLabel(), btn -> {
                cycleDist();
                saveConfig();
                btn.setMessage(distValueLabel());
            }).bounds(col2, y, bw, bh).build());

            // Hàng 4: Auto-Eat | Eat threshold
            y += step;
            addRenderableWidget(Button.builder(toggleLabel("Auto-Eat", autoEatEnabled), btn -> {
                autoEatEnabled = !autoEatEnabled;
                if (!autoEatEnabled) {
                    isEating = false;
                    releaseUseKey(client);
                }
                saveConfig();
                btn.setMessage(toggleLabel("Auto-Eat", autoEatEnabled));
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(eatValueLabel(), btn -> {
                cycleEatThreshold();
                saveConfig();
                btn.setMessage(eatValueLabel());
            }).bounds(col2, y, bw, bh).build());

            // Hàng 5: SafeOut | Safe Radius
            y += step;
            addRenderableWidget(Button.builder(toggleLabel("SafeOut (Staff)", autoLeaveEnabled), btn -> {
                autoLeaveEnabled = !autoLeaveEnabled;
                saveConfig();
                btn.setMessage(toggleLabel("SafeOut (Staff)", autoLeaveEnabled));
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(safeRangeLabel(), btn -> {
                cycleSafeRadius();
                saveConfig();
                btn.setMessage(safeRangeLabel());
            }).bounds(col2, y, bw, bh).build());

            // Hàng 6: Low HP Out | HP Limit
            y += step;
            addRenderableWidget(Button.builder(toggleLabel("Low HP Out", lowHpLeaveEnabled), btn -> {
                lowHpLeaveEnabled = !lowHpLeaveEnabled;
                saveConfig();
                btn.setMessage(toggleLabel("Low HP Out", lowHpLeaveEnabled));
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(hpLimitLabel(), btn -> {
                cycleHpThreshold();
                saveConfig();
                btn.setMessage(hpLimitLabel());
            }).bounds(col2, y, bw, bh).build());

            // Hàng 7: Auto-Swap Tool | Auto-Drop Trash
            y += step;
            addRenderableWidget(Button.builder(toggleLabel("Swap Tool", autoSwapToolEnabled), btn -> {
                autoSwapToolEnabled = !autoSwapToolEnabled;
                saveConfig();
                btn.setMessage(toggleLabel("Swap Tool", autoSwapToolEnabled));
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(toggleLabel("Drop Trash", autoDropTrashEnabled), btn -> {
                autoDropTrashEnabled = !autoDropTrashEnabled;
                saveConfig();
                btn.setMessage(toggleLabel("Drop Trash", autoDropTrashEnabled));
            }).bounds(col2, y, bw, bh).build());

            // Hàng 8: Humanize | HUD
            y += step;
            addRenderableWidget(Button.builder(toggleLabel("Humanize", humanizeEnabled), btn -> {
                humanizeEnabled = !humanizeEnabled;
                saveConfig();
                btn.setMessage(toggleLabel("Humanize", humanizeEnabled));
            }).bounds(col1, y, bw, bh).build());

            addRenderableWidget(Button.builder(toggleLabel("Show HUD", showHud), btn -> {
                showHud = !showHud;
                saveConfig();
                btn.setMessage(toggleLabel("Show HUD", showHud));
            }).bounds(col2, y, bw, bh).build());

            // Hàng 9: Ô nhập Filter (trái) & Friend (phải)
            y += step + 2;
            filterBox = new EditBox(this.font, col1, y, 104, bh, Component.literal("Filter"));
            filterBox.setMaxLength(32);
            filterBox.setValue(blockFilter == null ? "" : blockFilter);
            filterBox.setHint(Component.literal("Filter (vd: diamond)"));
            addRenderableWidget(filterBox);

            addRenderableWidget(Button.builder(Component.literal("Lọc"), btn -> {
                String val = filterBox.getValue().trim().toLowerCase(Locale.ROOT);
                blockFilter = val.isEmpty() ? null : val;
                saveConfig();
                if (client.player != null) {
                    chat(client.player, blockFilter == null
                            ? "§e[AutoMine] §fĐã tắt bộ lọc block."
                            : "§e[AutoMine] §fLọc block: §b" + blockFilter);
                }
            }).bounds(col1 + 108, y, 48, bh).build());

            friendBox = new EditBox(this.font, col2, y, 94, bh, Component.literal("Friend"));
            friendBox.setMaxLength(24);
            friendBox.setHint(Component.literal("Tên bạn (" + friendNames.size() + ")"));
            addRenderableWidget(friendBox);

            addRenderableWidget(Button.builder(Component.literal("+"), btn -> {
                String name = friendBox.getValue().trim().toLowerCase(Locale.ROOT);
                if (!name.isEmpty()) {
                    if (friendNames.contains(name)) {
                        friendNames.remove(name);
                        if (client.player != null) chat(client.player, "§e[AutoMine] §fĐã xóa bạn: §c" + name);
                    } else {
                        friendNames.add(name);
                        if (client.player != null) chat(client.player, "§e[AutoMine] §fĐã thêm bạn: §a" + name);
                    }
                    saveConfig();
                    friendBox.setValue("");
                    friendBox.setHint(Component.literal("Tên bạn (" + friendNames.size() + ")"));
                }
            }).bounds(col2 + 98, y, 28, bh).build());

            addRenderableWidget(Button.builder(Component.literal("X"), btn -> {
                friendNames.clear();
                saveConfig();
                friendBox.setHint(Component.literal("Tên bạn (0)"));
                if (client.player != null) {
                    chat(client.player, "§e[AutoMine] §fĐã xóa hết danh sách bạn bè.");
                }
            }).bounds(col2 + 128, y, 28, bh).build());
        }

        private Component toggleLabel(String name, boolean on) {
            return Component.literal(name + ": " + (on ? "§aON" : "§cOFF"));
        }

        private Component mineLabel() {
            return Component.literal("AutoMine [M]: " + (autoMineEnabled ? "§aON" : "§cOFF"));
        }

        private Component sizeLabel() {
            return Component.literal("Cỡ hầm: §b" + mineWidth + "x" + mineHeight);
        }

        private Component clearSelLabel() {
            return Component.literal(hasSelection() ? "§eXóa vùng :sel" : "§7Chưa có :sel");
        }

        private Component distValueLabel() {
            return Component.literal(String.format(Locale.ROOT, "Khoảng cách: §b%.1fm", approachDistance));
        }

        private Component eatValueLabel() {
            return Component.literal("Ăn khi đói: §b≤ " + eatThreshold + "/20");
        }

        private Component safeRangeLabel() {
            return Component.literal(String.format(Locale.ROOT, "Bán kính Out: §b%.0fm", safeRadius));
        }

        private Component hpLimitLabel() {
            return Component.literal("Out khi máu: §c≤ " + lowHpThreshold + "/20");
        }

        private void cycleSize() {
            for (int i = 0; i < SIZE_PRESETS.length; i++) {
                if (SIZE_PRESETS[i][0] == mineWidth && SIZE_PRESETS[i][1] == mineHeight) {
                    int next = (i + 1) % SIZE_PRESETS.length;
                    mineWidth = SIZE_PRESETS[next][0];
                    mineHeight = SIZE_PRESETS[next][1];
                    return;
                }
            }
            mineWidth = 1;
            mineHeight = 1;
        }

        private void cycleDist() {
            for (int i = 0; i < DIST_PRESETS.length; i++) {
                if (Math.abs(DIST_PRESETS[i] - approachDistance) < 0.05) {
                    approachDistance = DIST_PRESETS[(i + 1) % DIST_PRESETS.length];
                    return;
                }
            }
            approachDistance = DIST_PRESETS[1];
        }

        private void cycleEatThreshold() {
            for (int i = 0; i < EAT_PRESETS.length; i++) {
                if (EAT_PRESETS[i] == eatThreshold) {
                    eatThreshold = EAT_PRESETS[(i + 1) % EAT_PRESETS.length];
                    return;
                }
            }
            eatThreshold = 14;
        }

        private void cycleSafeRadius() {
            for (int i = 0; i < SAFE_PRESETS.length; i++) {
                if (Math.abs(SAFE_PRESETS[i] - safeRadius) < 0.5) {
                    safeRadius = SAFE_PRESETS[(i + 1) % SAFE_PRESETS.length];
                    return;
                }
            }
            safeRadius = 48.0;
        }

        private void cycleHpThreshold() {
            for (int i = 0; i < HP_PRESETS.length; i++) {
                if (HP_PRESETS[i] == lowHpThreshold) {
                    lowHpThreshold = HP_PRESETS[(i + 1) % HP_PRESETS.length];
                    return;
                }
            }
            lowHpThreshold = 8;
        }

        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            if (keyCode == GLFW.GLFW_KEY_RIGHT_SHIFT && !filterBox.isFocused() && !friendBox.isFocused()) {
                this.onClose();
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }

        @Override
        public void onClose() {
            saveConfig();
            super.onClose();
        }

        @Override
        public void renderBackground(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
            // Nền tối nhẹ toàn màn hình + khung bảng menu
            guiGraphics.fill(0, 0, this.width, this.height, 0x77000000);
            guiGraphics.fill(panelX, panelY, panelX + PANEL_W, panelY + PANEL_H, 0xE6141720);
            guiGraphics.fill(panelX, panelY, panelX + PANEL_W, panelY + 18, 0xFF1F2636);
            drawRectBorder(guiGraphics, panelX, panelY, PANEL_W, PANEL_H, 0xFF3E4C6B);
        }

        @Override
        public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
            super.render(guiGraphics, mouseX, mouseY, partialTick);
            guiGraphics.drawCenteredString(
                    this.font,
                    "§e§lAutoMine v3.0 §7— Menu Cài Đặt",
                    panelX + PANEL_W / 2,
                    panelY + 5,
                    0xFFFFFF
            );
            guiGraphics.drawCenteredString(
                    this.font,
                    "§7Chọn vùng bằng chat: §a:sel 1 §7và §a:sel 2 §7| Đóng: §fESC / Right Shift",
                    panelX + PANEL_W / 2,
                    panelY + PANEL_H - 12,
                    0xAAAAAA
            );
        }

        private void drawRectBorder(GuiGraphics g, int x, int y, int w, int h, int color) {
            g.fill(x, y, x + w, y + 1, color);
            g.fill(x, y + h - 1, x + w, y + h, color);
            g.fill(x, y, x + 1, y + h, color);
            g.fill(x + w - 1, y, x + w, y + h, color);
        }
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
        if (client.options.hideGui || !showHud) {
            return;
        }

        if (!autoMineEnabled && selPos1 == null && selPos2 == null && blockFilter == null) {
            return;
        }

        List<String> lines = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();

        String modeText = hasSelection() ? "SEL" : (mineWidth + "x" + mineHeight);
        String stateText = isEating ? "EATING" : (autoMineEnabled ? "ON" : "OFF");
        String distText = approachEnabled ? String.format(Locale.ROOT, "%.1fm", approachDistance) : "OFF";
        lines.add("AutoMine v3 [M | RShift]: " + stateText + " (" + modeText + " | Dist " + distText + ")");
        colors.add(isEating ? 0xFFFFAA00 : (autoMineEnabled ? 0xFFFFFF55 : 0xFFAAAAAA));

        String eatText = autoEatEnabled ? ("≤" + eatThreshold) : "OFF";
        String safeText = autoLeaveEnabled ? String.format(Locale.ROOT, "%.0fm", safeRadius) : "OFF";
        String hpText = lowHpLeaveEnabled ? ("≤" + lowHpThreshold) : "OFF";
        lines.add("Eat: " + eatText + " | Safe: " + safeText + " | HP: " + hpText);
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
