package com.addon4lert.baritone;

import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Single-page Baritone Control Panel (Quick Goto + Multi-Select Mining + Selection Tools + Global Controls)
 */
public class BaritoneControlScreen extends Screen {
    private static final int PANEL_W = 368;
    private static final int PANEL_H = 230;

    public static volatile boolean showHints = false;

    private static final String[] MINE_CATEGORIES = {
            "Ores",
            "Wood & Plants",
            "Common Blocks"
    };

    private static final String[][][] MINE_ITEMS = {
            {
                    {"Diamond Ore", "diamond_ore deepslate_diamond_ore"},
                    {"Ancient Debris", "ancient_debris"},
                    {"Iron Ore (+Raw)", "iron_ore deepslate_iron_ore raw_iron_block"},
                    {"Gold Ore (All)", "gold_ore deepslate_gold_ore nether_gold_ore raw_gold_block"},
                    {"Emerald Ore", "emerald_ore deepslate_emerald_ore"},
                    {"Lapis Ore", "lapis_ore deepslate_lapis_ore"},
                    {"Redstone Ore", "redstone_ore deepslate_redstone_ore"},
                    {"Coal Ore", "coal_ore deepslate_coal_ore"},
                    {"Copper Ore (+Raw)", "copper_ore deepslate_copper_ore raw_copper_block"},
                    {"Nether Quartz", "nether_quartz_ore"},
                    {"Nether Gold", "nether_gold_ore"},
                    {"Gilded Blackstone", "gilded_blackstone"},
                    {"Amethyst", "amethyst_cluster amethyst_block"},
                    {"All Overworld Ores", "diamond_ore deepslate_diamond_ore iron_ore deepslate_iron_ore gold_ore deepslate_gold_ore emerald_ore deepslate_emerald_ore lapis_ore deepslate_lapis_ore redstone_ore deepslate_redstone_ore coal_ore deepslate_coal_ore copper_ore deepslate_copper_ore"}
            },
            {
                    {"Oak Log", "oak_log"},
                    {"Birch Log", "birch_log"},
                    {"Spruce Log", "spruce_log"},
                    {"Jungle Log", "jungle_log"},
                    {"Dark Oak Log", "dark_oak_log"},
                    {"Acacia Log", "acacia_log"},
                    {"Mangrove Log", "mangrove_log"},
                    {"Cherry Log", "cherry_log"},
                    {"Crimson / Warped Stem", "crimson_stem warped_stem"},
                    {"Sugar Cane", "sugar_cane"},
                    {"Bamboo", "bamboo"},
                    {"Pumpkin / Melon", "pumpkin melon"},
                    {"Flowers", "dandelion poppy oxeye_daisy cornflower"},
                    {"Mushrooms", "red_mushroom brown_mushroom"}
            },
            {
                    {"Obsidian / Crying", "obsidian crying_obsidian"},
                    {"Sand / Red Sand", "sand red_sand"},
                    {"Gravel", "gravel"},
                    {"Clay", "clay"},
                    {"Ice / Packed / Blue", "ice packed_ice blue_ice"},
                    {"Glowstone", "glowstone"},
                    {"Soul Sand / Soil", "soul_sand soul_soil"},
                    {"Sponge", "sponge wet_sponge"},
                    {"Deepslate", "deepslate cobbled_deepslate"},
                    {"End Stone", "end_stone"}
            }
    };

    private static String savedFillBlock = "stone";
    private static int selectedCategory = 0;
    private static final Set<String> selectedMineKeys = new LinkedHashSet<>(List.of("0:0"));
    private static String cachedSelectedMineIds = null;

    private static void invalidateSelectedMineCache() {
        cachedSelectedMineIds = null;
    }

    private static String buildSelectedMineIds() {
        if (cachedSelectedMineIds != null) return cachedSelectedMineIds;
        Set<String> tokens = new LinkedHashSet<>();
        for (String key : selectedMineKeys) {
            String[] parts = key.split(":");
            if (parts.length != 2) continue;
            int c = Integer.parseInt(parts[0]), i = Integer.parseInt(parts[1]);
            if (c >= 0 && c < MINE_ITEMS.length && i >= 0 && i < MINE_ITEMS[c].length) {
                for (String tok : MINE_ITEMS[c][i][1].split("\s+")) {
                    if (!tok.isBlank()) tokens.add(tok);
                }
            }
        }
        cachedSelectedMineIds = String.join(" ", tokens);
        return cachedSelectedMineIds;
    }

    private static String getSelectedSummary() {
        if (selectedMineKeys.isEmpty()) return "None";
        if (selectedMineKeys.size() == 1) {
            String[] parts = selectedMineKeys.iterator().next().split(":");
            int c = Integer.parseInt(parts[0]), i = Integer.parseInt(parts[1]);
            if (c >= 0 && c < MINE_ITEMS.length && i >= 0 && i < MINE_ITEMS[c].length) return MINE_ITEMS[c][i][0];
        }
        return selectedMineKeys.size() + " selected";
    }

    private static String getSelectedNamesText() {
        if (selectedMineKeys.isEmpty()) return "(None)";
        StringBuilder sb = new StringBuilder();
        for (String key : selectedMineKeys) {
            String[] parts = key.split(":");
            if (parts.length != 2) continue;
            int c = Integer.parseInt(parts[0]), i = Integer.parseInt(parts[1]);
            if (c >= 0 && c < MINE_ITEMS.length && i >= 0 && i < MINE_ITEMS[c].length) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(MINE_ITEMS[c][i][0]);
            }
        }
        String res = sb.toString();
        return res.length() > 26 ? res.substring(0, 26) + "..." : res;
    }

    private static void sendHint(Minecraft mc, String msg) {
        if (showHints && mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }

    private boolean catDropdownOpen = false;
    private boolean itemDropdownOpen = false;
    private int itemDropdownScroll = 0;

    private int left;
    private int top;

    private EditBox fillBox;
    private Button catDropdownBtn;

    public BaritoneControlScreen() {
        super(Component.literal("Baritone Control Panel"));
    }

    @Override
    protected void init() {
        this.left = (this.width - PANEL_W) / 2;
        this.top = (this.height - PANEL_H) / 2;
        this.catDropdownOpen = false;
        this.itemDropdownOpen = false;

        // 1. Quick Navigation
        int pathY = top + 36;
        addRenderableWidget(Button.builder(Component.literal("Last Death"), b -> {
            goToLastDeath();
            this.onClose();
        }).bounds(left + 12, pathY, 112, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Surface"), b -> {
            goToSurface();
            this.onClose();
        }).bounds(left + 128, pathY, 112, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Explore"), b -> {
            BaritoneBridge.execute("explore");
            this.onClose();
        }).bounds(left + 244, pathY, 112, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Nether Portal"), b -> {
            BaritoneBridge.execute("goto nether_portal");
            this.onClose();
        }).bounds(left + 12, pathY + 24, 112, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Ender Chest"), b -> {
            BaritoneBridge.execute("goto ender_chest");
            this.onClose();
        }).bounds(left + 128, pathY + 24, 112, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Spawner"), b -> {
            BaritoneBridge.execute("goto spawner");
            this.onClose();
        }).bounds(left + 244, pathY + 24, 112, 20).build());

        // 2. Multi-Select Mining
        int mineY = top + 98;
        if (selectedCategory < 0 || selectedCategory >= MINE_CATEGORIES.length) selectedCategory = 0;

        catDropdownBtn = Button.builder(
                Component.literal("Category: §e" + MINE_CATEGORIES[selectedCategory] + " §7v"),
                b -> {
                    catDropdownOpen = !catDropdownOpen;
                    itemDropdownOpen = false;
                }
        ).bounds(left + 12, mineY, 102, 20).build();
        addRenderableWidget(catDropdownBtn);

        addRenderableWidget(Button.builder(
                Component.literal("Select: §b" + getSelectedSummary() + " §7v"),
                b -> {
                    itemDropdownOpen = !itemDropdownOpen;
                    catDropdownOpen = false;
                    itemDropdownScroll = 0;
                }
        ).bounds(left + 118, mineY, 126, 20).build());

        addRenderableWidget(Button.builder(Component.literal("Clear"), b -> {
            selectedMineKeys.clear();
            invalidateSelectedMineCache();
            this.rebuildWidgets();
        }).bounds(left + 248, mineY, 42, 20).build());

        addRenderableWidget(Button.builder(Component.literal("§aStart Mining"), b -> {
            String blockIds = buildSelectedMineIds();
            if (!blockIds.isEmpty()) {
                BaritoneBridge.execute("mine " + blockIds);
                this.onClose();
            }
        }).bounds(left + 294, mineY, 62, 20).build());

        // 3. Selection Tools
        int selY = top + 148;
        addRenderableWidget(Button.builder(Component.literal("Set pos1"), b -> BaritoneBridge.execute("sel pos1"))
                .bounds(left + 12, selY, 112, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Set pos2"), b -> BaritoneBridge.execute("sel pos2"))
                .bounds(left + 128, selY, 112, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Clear Sel"), b -> BaritoneBridge.execute("sel clear"))
                .bounds(left + 244, selY, 112, 20).build());

        fillBox = new EditBox(this.font, left + 12, selY + 24, 168, 18, Component.literal("Fill Block"));
        fillBox.setMaxLength(256);
        fillBox.setValue(savedFillBlock);
        fillBox.setHint(Component.literal("Block ID to fill (e.g. stone)"));
        addRenderableWidget(fillBox);

        addRenderableWidget(Button.builder(Component.literal("Fill Sel"), b -> {
            saveFieldValues();
            if (!savedFillBlock.isBlank()) {
                BaritoneBridge.execute("sel fill " + savedFillBlock.trim());
                this.onClose();
            }
        }).bounds(left + 184, selY + 24, 84, 18).build());

        addRenderableWidget(Button.builder(Component.literal("Clear Area"), b -> {
            BaritoneBridge.execute("sel cleararea");
            this.onClose();
        }).bounds(left + 272, selY + 24, 84, 18).build());

        // Bottom Global Controls: Pause / Resume / Stop / Clear Goal
        int barY = top + PANEL_H - 28;
        int gw = (PANEL_W - 30) / 4;
        addRenderableWidget(Button.builder(Component.literal("Pause"), b -> BaritoneBridge.execute("pause"))
                .bounds(left + 12, barY, gw, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Resume"), b -> BaritoneBridge.execute("resume"))
                .bounds(left + 14 + gw, barY, gw, 20).build());
        addRenderableWidget(Button.builder(Component.literal("§cStop"), b -> BaritoneTimerBridge.cancelBaritoneAndRestoreBreak())
                .bounds(left + 16 + gw * 2, barY, gw, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Clear Goal"), b -> BaritoneBridge.execute("goal clear"))
                .bounds(left + 18 + gw * 3, barY, gw, 20).build());
    }

    private void goToLastDeath() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            BaritoneBridge.execute("wp goto death");
            return;
        }
        var opt = mc.player.getLastDeathLocation();
        if (opt.isPresent()) {
            var gp = opt.get();
            var pos = gp.pos();
            if (!gp.dimension().equals(mc.level.dimension())) {
                sendHint(mc, "§e[Baritone] Last death was in §f" + gp.dimension().identifier()
                        + " §e(" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "). Enter that dimension first.");
                return;
            }
            sendHint(mc, "§a[Baritone] Heading to last death point: §e(" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ")");
            BaritoneBridge.execute("goto " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
        } else {
            sendHint(mc, "§e[Baritone] No vanilla death pos found; falling back to #wp goto death...");
            BaritoneBridge.execute("wp goto death");
        }
    }

    private void goToSurface() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            BaritoneBridge.execute("surface");
            return;
        }
        if (mc.level.dimensionType().hasCeiling()) {
            sendHint(mc, "§e[Baritone] Current dimension has a ceiling (e.g. Nether); cannot route to surface.");
            return;
        }
        BlockPos feet = mc.player.blockPosition();
        int bestX = feet.getX(), bestY = Integer.MIN_VALUE, bestZ = feet.getZ();
        double bestDistSq = Double.MAX_VALUE;
        for (int r = 0; r <= 24; r += 2) {
            for (int dx = -r; dx <= r; dx += (r == 0 ? 1 : 2)) {
                for (int dz = -r; dz <= r; dz += (r == 0 ? 1 : 2)) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    int tx = feet.getX() + dx;
                    int tz = feet.getZ() + dz;
                    int sy = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, tx, tz);
                    if (sy <= feet.getY() + 1) continue;
                    BlockPos below = new BlockPos(tx, sy - 1, tz);
                    if (!mc.level.getFluidState(below).isEmpty()) continue;
                    double dSq = dx * dx + dz * dz;
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        bestX = tx;
                        bestY = sy;
                        bestZ = tz;
                    }
                }
            }
            if (bestY != Integer.MIN_VALUE) break;
        }
        if (bestY != Integer.MIN_VALUE) {
            sendHint(mc, "§a[Baritone] Heading to nearest surface: §e(" + bestX + ", " + bestY + ", " + bestZ + ")");
            BaritoneBridge.execute("goto " + bestX + " " + bestY + " " + bestZ);
        } else {
            sendHint(mc, "§e[Baritone] Already near surface; running #surface...");
            BaritoneBridge.execute("surface");
        }
    }

    private void saveFieldValues() {
        if (fillBox != null) savedFillBlock = fillBox.getValue();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
        double mouseX = event.x();
        double mouseY = event.y();
        int button = event.button();
        if (button == 0) {
            int dropY = top + 118;
            int rowH = 16;
            if (catDropdownOpen) {
                int dx = left + 12, dy = dropY, dw = 102, dh = MINE_CATEGORIES.length * rowH;
                if (mouseX >= dx && mouseX <= dx + dw && mouseY >= dy && mouseY <= dy + dh) {
                    int idx = (int) ((mouseY - dy) / rowH);
                    if (idx >= 0 && idx < MINE_CATEGORIES.length) {
                        selectedCategory = idx;
                        itemDropdownScroll = 0;
                        if (catDropdownBtn != null) {
                            catDropdownBtn.setMessage(Component.literal("Category: §e" + MINE_CATEGORIES[selectedCategory] + " §7v"));
                        }
                        catDropdownOpen = false;
                        itemDropdownOpen = true;
                        return true;
                    }
                }
                catDropdownOpen = false;
            }
            if (itemDropdownOpen) {
                String[][] items = MINE_ITEMS[selectedCategory];
                int visible = Math.min(6, items.length);
                int dx = left + 118, dy = dropY, dw = 152, dh = visible * rowH;
                if (mouseX >= dx && mouseX <= dx + dw && mouseY >= dy && mouseY <= dy + dh) {
                    int idx = itemDropdownScroll + (int) ((mouseY - dy) / rowH);
                    if (idx >= 0 && idx < items.length) {
                        String key = selectedCategory + ":" + idx;
                        if (selectedMineKeys.contains(key)) selectedMineKeys.remove(key);
                        else selectedMineKeys.add(key);
                        invalidateSelectedMineCache();
                        return true;
                    }
                }
                itemDropdownOpen = false;
                this.rebuildWidgets();
                return true;
            }
        }
        return super.mouseClicked(event, doubled);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (itemDropdownOpen) {
            String[][] items = MINE_ITEMS[selectedCategory];
            int maxScroll = Math.max(0, items.length - 6);
            if (scrollY < 0 && itemDropdownScroll < maxScroll) {
                itemDropdownScroll++;
                return true;
            } else if (scrollY > 0 && itemDropdownScroll > 0) {
                itemDropdownScroll--;
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public void onClose() {
        saveFieldValues();
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(left, top, left + PANEL_W, top + PANEL_H, 0xD0121620);
        graphics.outline(left, top, PANEL_W, PANEL_H, 0xFF475569);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);

        graphics.text(this.font, "Baritone Control Panel", left + 12, top + 8, 0xFFFFFFFF, true);
        String status = BaritoneBridge.isBaritoneLoaded() ? "§aBaritone API Ready" : "§eChat Command Mode (#)";
        graphics.text(this.font, status, left + PANEL_W - this.font.width(status) - 12, top + 8, 0xFFFFFFFF, true);

        graphics.text(this.font, "Quick Navigation:", left + 12, top + 24, 0xFFCBD5E1, true);
        graphics.text(this.font, "Multi-Select Mining (scroll dropdown):", left + 12, top + 86, 0xFFCBD5E1, true);
        graphics.text(this.font, "§7Selected (" + selectedMineKeys.size() + "): §f" + getSelectedNamesText(), left + 12, top + 122, 0xFFCBD5E1, false);
        graphics.text(this.font, "Selection Tools:", left + 12, top + 136, 0xFFCBD5E1, true);

        int dropY = top + 118;
        int rowH = 16;
        if (catDropdownOpen) {
            int dx = left + 12, dy = dropY, dw = 102, dh = MINE_CATEGORIES.length * rowH;
            graphics.fill(dx, dy, dx + dw, dy + dh, 0xF21E293B);
            graphics.outline(dx, dy, dw, dh, 0xFF38BDF8);
            for (int i = 0; i < MINE_CATEGORIES.length; i++) {
                int ry = dy + i * rowH;
                boolean hov = mouseX >= dx && mouseX <= dx + dw && mouseY >= ry && mouseY < ry + rowH;
                if (hov || i == selectedCategory) {
                    graphics.fill(dx + 1, ry + 1, dx + dw - 1, ry + rowH - 1, hov ? 0xCC3B82F6 : 0x663B82F6);
                }
                graphics.text(this.font, MINE_CATEGORIES[i], dx + 6, ry + 4, 0xFFFFFFFF, true);
            }
        }
        if (itemDropdownOpen) {
            String[][] items = MINE_ITEMS[selectedCategory];
            int visible = Math.min(6, items.length);
            int dx = left + 118, dy = dropY, dw = 152, dh = visible * rowH;
            graphics.fill(dx, dy, dx + dw, dy + dh, 0xF21E293B);
            graphics.outline(dx, dy, dw, dh, 0xFF38BDF8);
            for (int i = 0; i < visible; i++) {
                int idx = itemDropdownScroll + i;
                if (idx >= items.length) break;
                int ry = dy + i * rowH;
                boolean checked = selectedMineKeys.contains(selectedCategory + ":" + idx);
                boolean hov = mouseX >= dx && mouseX <= dx + dw && mouseY >= ry && mouseY < ry + rowH;
                if (hov || checked) {
                    graphics.fill(dx + 1, ry + 1, dx + dw - 1, ry + rowH - 1, hov ? 0xCC3B82F6 : 0x553B82F6);
                }
                String prefix = checked ? "§a[x] §f" : "§7[ ] §f";
                graphics.text(this.font, prefix + items[idx][0], dx + 6, ry + 4, 0xFFFFFFFF, true);
            }
            if (items.length > 6) {
                String sc = (itemDropdownScroll + 1) + "-" + (itemDropdownScroll + visible) + "/" + items.length;
                graphics.text(this.font, "§7" + sc, dx + dw - this.font.width(sc) - 4, dy + dh + 2, 0xFF94A3B8, false);
            }
        }
    }
}
