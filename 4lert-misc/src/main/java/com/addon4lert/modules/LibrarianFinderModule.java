package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnchantmentListSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Set;
import java.util.UUID;

public class LibrarianFinderModule extends Module {
    private enum State {
        CHECK_INITIAL,
        BREAK_LECTERN,
        WAIT_JOB_LOST,
        PLACE_LECTERN,
        WAIT_JOB_GAINED,
        OPEN_TRADE,
        WAIT_OFFERS
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgTiming = settings.createGroup("Timing & Safety");

    private final Setting<Set<ResourceKey<Enchantment>>> targetEnchantments = sgGeneral.add(new EnchantmentListSetting.Builder()
            .name("target-enchantments")
            .description("Enchanted books to search for.")
            .defaultValue(Enchantments.MENDING)
            .build());

    private final Setting<Boolean> requireMaxLevel = sgGeneral.add(new BoolSetting.Builder()
            .name("require-max-level")
            .description("Only accept the enchantment's vanilla maximum level.")
            .defaultValue(true)
            .build());

    private final Setting<Integer> minLevel = sgGeneral.add(new IntSetting.Builder()
            .name("min-level")
            .description("Minimum enchantment level when require-max-level is disabled.")
            .defaultValue(1)
            .range(1, 5)
            .sliderRange(1, 5)
            .visible(() -> !requireMaxLevel.get())
            .build());

    private final Setting<Integer> maxPrice = sgGeneral.add(new IntSetting.Builder()
            .name("max-price")
            .description("Maximum emerald price allowed.")
            .defaultValue(20)
            .range(1, 64)
            .sliderRange(5, 64)
            .build());

    private final Setting<Boolean> showHints = sgGeneral.add(new BoolSetting.Builder()
            .name("show-hints")
            .description("Show chat and actionbar status messages.")
            .defaultValue(true)
            .build());

    private final Setting<Double> searchRadius = sgTiming.add(new DoubleSetting.Builder()
            .name("search-radius")
            .description("Radius to locate the villager and lectern when activated.")
            .defaultValue(4.5)
            .range(2.0, 6.0)
            .sliderRange(2.0, 6.0)
            .build());

    private final Setting<Integer> actionDelay = sgTiming.add(new IntSetting.Builder()
            .name("action-delay")
            .description("Delay in ticks between actions for multiplayer stability.")
            .defaultValue(3)
            .range(0, 20)
            .sliderRange(0, 20)
            .build());

    private final Setting<Integer> minAxeDurability = sgTiming.add(new IntSetting.Builder()
            .name("min-axe-durability")
            .description("Stop automatically if your axe durability drops to or below this value (0 = disabled).")
            .defaultValue(5)
            .range(0, 50)
            .sliderRange(0, 50)
            .build());

    private static final Color LECTERN_BOX_COLOR = new Color(56, 189, 248, 220);
    private static final Color VILLAGER_BOX_COLOR = new Color(245, 76, 217, 220);

    private State state = State.CHECK_INITIAL;
    private UUID villagerUuid = null;
    private Villager cachedVillager = null;
    private BlockPos lecternPos = null;
    private int delayTicks = 0;
    private int stateTicks = 0;
    private int rerollCount = 0;
    private boolean startedBreaking = false;

    public LibrarianFinderModule() {
        super(Addon4lert.CATEGORY_MISC, "librarian-finder", "Automatically breaks & replaces a lectern to reroll librarian enchanted book trades.");
    }

    private void sendChat(String msg) {
        if (showHints.get() && mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }

    private void sendActionBar(String msg) {
        if (showHints.get() && mc != null && mc.player != null) {
            mc.player.sendOverlayMessage(Component.literal(msg));
        }
    }

    @Override
    public void onActivate() {
        if (mc == null || mc.player == null || mc.level == null) {
            toggle();
            return;
        }
        if (targetEnchantments.get().isEmpty()) {
            sendChat("§c[Librarian] Select at least one target enchantment first!");
            toggle();
            return;
        }

        double radius = searchRadius.get();
        Villager v = findVillager(radius);
        if (v == null) {
            sendChat("§c[Librarian] No adult villager found within " + String.format("%.1f", radius) + " blocks!");
            toggle();
            return;
        }
        BlockPos l = findLectern(v, radius);
        if (l == null) {
            sendChat("§c[Librarian] No lectern found within " + String.format("%.1f", radius) + " blocks!");
            toggle();
            return;
        }

        villagerUuid = v.getUUID();
        cachedVillager = v;
        lecternPos = l.immutable();
        state = State.CHECK_INITIAL;
        delayTicks = 0;
        stateTicks = 0;
        rerollCount = 0;
        startedBreaking = false;
        sendChat("§a[Librarian] Started! Locked lectern at §e(" + lecternPos.getX() + ", " + lecternPos.getY() + ", " + lecternPos.getZ() + ")");
    }

    @Override
    public void onDeactivate() {
        if (mc != null && mc.gameMode != null && startedBreaking) {
            mc.gameMode.stopDestroyBlock();
        }
        villagerUuid = null;
        cachedVillager = null;
        lecternPos = null;
        startedBreaking = false;
    }

    private Villager findVillager(double radius) {
        if (mc.hitResult instanceof EntityHitResult ehr && ehr.getEntity() instanceof Villager v && !v.isBaby() && v.isAlive()) {
            return v;
        }
        double maxSq = radius * radius;
        Villager best = null;
        double bestDist = Double.MAX_VALUE;
        AABB box = mc.player.getBoundingBox().inflate(radius);
        for (Villager v : mc.level.getEntitiesOfClass(Villager.class, box, e -> e.isAlive() && !e.isBaby())) {
            double d = mc.player.distanceToSqr(v);
            if (d <= maxSq && d < bestDist) {
                bestDist = d;
                best = v;
            }
        }
        return best;
    }

    private BlockPos findLectern(Villager v, double radius) {
        if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            if (mc.level.getBlockState(bhr.getBlockPos()).is(Blocks.LECTERN)) {
                return bhr.getBlockPos();
            }
        }
        int r = Mth.ceil(radius);
        BlockPos center = mc.player.blockPosition();
        int cx = center.getX(), cy = center.getY(), cz = center.getZ();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        Vec3 eye = mc.player.getEyePosition();
        Vec3 vPos = v.position();
        double maxSq = (radius + 0.5) * (radius + 0.5);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dx = -r; dx <= r; dx++) {
            int bx = cx + dx;
            for (int dy = -2; dy <= 3; dy++) {
                int by = cy + dy;
                for (int dz = -r; dz <= r; dz++) {
                    int bz = cz + dz;
                    cursor.set(bx, by, bz);
                    if (mc.level.getBlockState(cursor).is(Blocks.LECTERN)) {
                        double px = bx + 0.5, py = by + 0.5, pz = bz + 0.5;
                        double playerSq = eye.distanceToSqr(px, py, pz);
                        if (playerSq <= maxSq) {
                            double d = vPos.distanceToSqr(px, py, pz);
                            if (d < bestDist) {
                                bestDist = d;
                                best = cursor.immutable();
                            }
                        }
                    }
                }
            }
        }
        return best;
    }

    private Villager getLockedVillager() {
        if (cachedVillager != null && cachedVillager.isAlive() && !cachedVillager.isRemoved()
                && villagerUuid != null && villagerUuid.equals(cachedVillager.getUUID())) {
            return cachedVillager;
        }
        if (villagerUuid == null || mc.level == null) return null;
        AABB box = mc.player.getBoundingBox().inflate(searchRadius.get() + 4.0);
        for (Villager v : mc.level.getEntitiesOfClass(Villager.class, box, e -> villagerUuid.equals(e.getUUID()))) {
            cachedVillager = v;
            return v;
        }
        cachedVillager = null;
        return null;
    }

    private void lookAt(Vec3 target) {
        Vec3 eye = mc.player.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
        mc.player.setYRot(yaw);
        mc.player.setXRot(Mth.clamp(pitch, -90.0F, 90.0F));
    }

    private boolean selectBestAxe() {
        int minDur = minAxeDurability.get();
        int bestSlot = -1;
        float bestSpeed = -1.0F;
        for (int i = 0; i < 9; i++) {
            ItemStack st = mc.player.getInventory().getItem(i);
            if (!st.is(ItemTags.AXES)) continue;
            int remaining = st.getMaxDamage() - st.getDamageValue();
            if (minDur > 0 && st.isDamageableItem() && remaining <= minDur) continue;
            float spd = st.getDestroySpeed(Blocks.LECTERN.defaultBlockState());
            if (spd > bestSpeed) {
                bestSpeed = spd;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) {
            // Check if player has an axe that is below min durability
            for (int i = 0; i < 9; i++) {
                ItemStack st = mc.player.getInventory().getItem(i);
                if (st.is(ItemTags.AXES) && minDur > 0 && st.isDamageableItem() && (st.getMaxDamage() - st.getDamageValue()) <= minDur) {
                    sendChat("§c[Librarian] Stopped: axe durability reached safety limit (" + minDur + ").");
                    toggle();
                    return false;
                }
            }
            return true; // No axe in hotbar, break by hand
        }
        if (mc.player.getInventory().getSelectedSlot() != bestSlot) {
            mc.player.getInventory().setSelectedSlot(bestSlot);
            if (mc.getConnection() != null) {
                mc.getConnection().send(new ServerboundSetCarriedItemPacket(bestSlot));
            }
        }
        return true;
    }

    private InteractionHand selectLecternHand() {
        if (mc.player.getOffhandItem().is(Items.LECTERN)) {
            return InteractionHand.OFF_HAND;
        }
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getItem(i).is(Items.LECTERN)) {
                if (mc.player.getInventory().getSelectedSlot() != i) {
                    mc.player.getInventory().setSelectedSlot(i);
                    if (mc.getConnection() != null) {
                        mc.getConnection().send(new ServerboundSetCarriedItemPacket(i));
                    }
                }
                return InteractionHand.MAIN_HAND;
            }
        }
        return null;
    }

    private void transition(State next, int delay) {
        state = next;
        delayTicks = delay;
        stateTicks = 0;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null || mc.gameMode == null) {
            toggle();
            return;
        }
        Villager villager = getLockedVillager();
        if (villager == null || !villager.isAlive()) {
            sendChat("§c[Librarian] Target villager lost!");
            toggle();
            return;
        }

        if (delayTicks > 0) {
            delayTicks--;
            return;
        }
        stateTicks++;

        switch (state) {
            case CHECK_INITIAL -> {
                if (villager.getVillagerData().profession().is(VillagerProfession.LIBRARIAN)) {
                    transition(State.OPEN_TRADE, actionDelay.get());
                } else if (mc.level.getBlockState(lecternPos).is(Blocks.LECTERN)) {
                    transition(State.WAIT_JOB_GAINED, 0);
                } else {
                    transition(State.PLACE_LECTERN, actionDelay.get());
                }
            }

            case BREAK_LECTERN -> {
                if (mc.level.getBlockState(lecternPos).isAir()) {
                    startedBreaking = false;
                    transition(State.WAIT_JOB_LOST, actionDelay.get());
                    return;
                }
                if (!selectBestAxe()) return;
                lookAt(Vec3.atCenterOf(lecternPos));
                Direction face = Direction.UP;
                if (!startedBreaking) {
                    mc.gameMode.startDestroyBlock(lecternPos, face);
                    startedBreaking = true;
                } else {
                    mc.gameMode.continueDestroyBlock(lecternPos, face);
                }
                mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
            }

            case WAIT_JOB_LOST -> {
                if (villager.getVillagerData().profession().is(VillagerProfession.NONE)) {
                    transition(State.PLACE_LECTERN, actionDelay.get());
                } else if (stateTicks > 100) {
                    sendChat("§c[Librarian] Villager did not lose profession (already traded or another lectern nearby?).");
                    toggle();
                }
            }

            case PLACE_LECTERN -> {
                if (mc.level.getBlockState(lecternPos).is(Blocks.LECTERN)) {
                    transition(State.WAIT_JOB_GAINED, actionDelay.get());
                    return;
                }
                InteractionHand hand = selectLecternHand();
                if (hand == null) {
                    if (stateTicks > 60) {
                        sendChat("§c[Librarian] No lectern found in hotbar or offhand!");
                        toggle();
                    }
                    return;
                }
                BlockPos support = lecternPos.below();
                Direction placeFace = Direction.UP;
                if (mc.level.getBlockState(support).isAir()) {
                    for (Direction dir : Direction.values()) {
                        BlockPos neighbor = lecternPos.relative(dir);
                        if (!mc.level.getBlockState(neighbor).isAir()) {
                            support = neighbor;
                            placeFace = dir.getOpposite();
                            break;
                        }
                    }
                }
                Vec3 hitVec = Vec3.atCenterOf(support).add(
                        placeFace.getStepX() * 0.5,
                        placeFace.getStepY() * 0.5,
                        placeFace.getStepZ() * 0.5
                );
                lookAt(hitVec);
                BlockHitResult hit = new BlockHitResult(hitVec, placeFace, support, false);
                mc.gameMode.useItemOn(mc.player, hand, hit);
                mc.player.swing(hand, SwingAnimation.DEFAULT, false);
                delayTicks = actionDelay.get();
            }

            case WAIT_JOB_GAINED -> {
                if (villager.getVillagerData().profession().is(VillagerProfession.LIBRARIAN)) {
                    transition(State.OPEN_TRADE, actionDelay.get());
                } else if (stateTicks > 120) {
                    sendChat("§e[Librarian] Villager didn't claim lectern (nighttime or busy), retrying break...");
                    transition(State.BREAK_LECTERN, actionDelay.get());
                }
            }

            case OPEN_TRADE -> {
                lookAt(villager.getBoundingBox().getCenter());
                EntityHitResult hit = new EntityHitResult(villager, villager.getBoundingBox().getCenter());
                mc.gameMode.interact(mc.player, villager, hit, InteractionHand.MAIN_HAND);
                mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
                transition(State.WAIT_OFFERS, 1);
            }

            case WAIT_OFFERS -> {
                if (!(mc.player.containerMenu instanceof MerchantMenu menu)) {
                    if (stateTicks > 30) {
                        transition(State.OPEN_TRADE, actionDelay.get());
                    }
                    return;
                }
                if (menu.getOffers().isEmpty()) {
                    if (stateTicks > 30) {
                        mc.player.closeContainer();
                        transition(State.OPEN_TRADE, actionDelay.get());
                    }
                    return;
                }

                String lastBookSummary = "No Book";
                for (MerchantOffer offer : menu.getOffers()) {
                    ItemStack result = offer.getResult();
                    if (!result.is(Items.ENCHANTED_BOOK)) continue;
                    ItemEnchantments stored = result.get(DataComponents.STORED_ENCHANTMENTS);
                    if (stored == null || stored.isEmpty()) continue;

                    ItemStack costA = offer.getCostA();
                    int price = costA.is(Items.EMERALD) ? costA.getCount() : Integer.MAX_VALUE;

                    for (Object2IntMap.Entry<Holder<Enchantment>> entry : stored.entrySet()) {
                        Holder<Enchantment> holder = entry.getKey();
                        int level = entry.getIntValue();
                        String enchName = Enchantment.getFullname(holder, level).getString();
                        lastBookSummary = enchName + " (" + price + " em)";

                        ResourceKey<Enchantment> key = holder.unwrapKey().orElse(null);
                        if (key != null && targetEnchantments.get().contains(key)) {
                            int neededLvl = requireMaxLevel.get() ? holder.value().getMaxLevel() : minLevel.get();
                            if (level >= neededLvl && price <= maxPrice.get()) {
                                mc.player.playSound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0F, 1.0F);
                                sendChat("§a§l[Librarian] Found target after " + rerollCount + " rerolls: §e"
                                        + enchName + " §afor §e" + price + " emeralds§a!");
                                toggle();
                                return;
                            }
                        }
                    }
                }

                // Not matched: close trade screen and reroll
                rerollCount++;
                sendActionBar("§b[Librarian] Reroll #" + rerollCount + " §7| Last: §f" + lastBookSummary);
                mc.player.closeContainer();
                transition(State.BREAK_LECTERN, actionDelay.get());
            }
        }
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (lecternPos != null) {
            event.renderer.box(lecternPos, LECTERN_BOX_COLOR, LECTERN_BOX_COLOR, ShapeMode.Lines, 0);
        }
        Villager v = cachedVillager;
        if (v != null && v.isAlive() && !v.isRemoved()) {
            event.renderer.box(v.getBoundingBox(), VILLAGER_BOX_COLOR, VILLAGER_BOX_COLOR, ShapeMode.Lines, 0);
        }
    }

    @Override
    public String getInfoString() {
        return "#" + rerollCount;
    }
}
