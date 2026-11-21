package com.macehelper;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.InteractionResult;
import net.minecraft.tags.ItemTags;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
public class MaceHelperClient implements ClientModInitializer {
    public static class Config {
        public boolean enabled = true;
        public boolean playersOnly = true;
        public boolean autoSwap = true;
        public boolean preSwap = true;
        public boolean swapBack = true;
        public boolean breachSwap = true;
        public boolean critAssist = true;
        public int preSwapRange = 10;
        public float minFall = 1.5f;
        public int minDelay = 1;
        public int maxDelay = 3;
        public int pearlKey = -1;
        public int elytraKey = -1;
        public int windKey = -1;
        public int pearlWindDelay = 5;
        public boolean windLookDown = true;
        public int windPitch = 90;
        public int windThrowDelay = 0;
        public boolean aimAssist = true;
        public int aimSpeed = 12;
        public int aimFov = 60;
        public int aimRange = 5;
        public int aimStrength = 50;
        static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
        static Path file() {
            return FabricLoader.getInstance().getConfigDir().resolve("macehelper.json");
        }
        static Path oldFile() {
            return FabricLoader.getInstance().getConfigDir().resolve("automace.json");
        }
        static Config load() {
            try {
                Path p = Files.exists(file()) ? file() : oldFile();
                if (Files.exists(p)) {
                    Config c = GSON.fromJson(Files.readString(p), Config.class);
                    if (c != null) return c;
                }
            } catch (Exception ignored) {}
            return new Config();
        }
        void save() {
            try {
                Files.writeString(file(), GSON.toJson(this));
            } catch (IOException ignored) {}
        }
    }
    static Config cfg = Config.load();
    static KeyMapping menuKey;
    private final Random rng = new Random();
    private int delay = -1;
    private int swapBackIn = -1;
    private int prevSlot = -1;
    private int autoMaceSelectedSlot = -1;
    // Breach swap state. Keep the selected slot we switched to so we only
    // restore the previous slot if the player has not changed it manually.
    private int breachSlot = -1;
    private int breachSelectedSlot = -1;
    private int breachBackIn = -1;
    private boolean critReleased;
    private record Step(Consumer<Minecraft> run, int waitAfter, Predicate<Minecraft> until, int timeout) {}
    private final ArrayDeque<Step> queue = new ArrayDeque<>();
    private int macroWait = 0;
    private int holdTicks = 0;
    private int elytraLock = 0;
    private boolean pearlWas, elytraWas, windWas;
    @Override
    public void onInitializeClient() {
        menuKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "Mace Helper: abrir menu", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, "Mace Helper"));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        AttackEntityCallback.EVENT.register((pl, level, hand, entity, hit) -> {
            onAttack(pl, level.isClientSide, entity);
            return InteractionResult.PASS;
        });
    }
    private void onAttack(Player pl, boolean client, Entity target) {
        Minecraft mc = Minecraft.getInstance();
        if (!client || !cfg.enabled || !cfg.breachSwap || pl != mc.player
                || breachSlot >= 0 || mc.getConnection() == null) return;
        if (!(target instanceof LivingEntity) || !((LivingEntity) target).isAlive()
                || (cfg.playersOnly && !(target instanceof Player))) return;
        if (pl.getMainHandItem().is(Items.MACE)) return;

        // Only use a Breach mace from the hotbar; do not move inventory items
        // or interfere with the player's inventory layout.
        for (int i = 0; i < 9; i++) {
            ItemStack stack = pl.getInventory().getItem(i);
            if (!stack.is(Items.MACE)
                    || stack.getEnchantments().keySet().stream().noneMatch(enchantment -> enchantment.is(Enchantments.BREACH))) continue;

            int previousSlot = pl.getInventory().selected;
            if (i == previousSlot) return;

            breachSlot = previousSlot;
            breachSelectedSlot = i;
            breachBackIn = 1;
            selectAndSync(pl, i);
            return;
        }
    }
    private void selectAndSync(Player player, int slot) {
        if (slot < 0 || slot > 8) return;
        player.getInventory().selected = slot;
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() != null) {
            mc.getConnection().send(new ServerboundSetCarriedItemPacket(slot));
        }
    }

    private void restoreBreachSlot(Minecraft mc) {
        if (mc.player != null && breachSlot >= 0) {
            // Do not overwrite a manual slot change made after the swap.
            if (mc.player.getInventory().selected == breachSelectedSlot) {
                selectAndSync(mc.player, breachSlot);
            }
        }
        breachSlot = -1;
        breachSelectedSlot = -1;
        breachBackIn = -1;
    }

    private void tick(Minecraft mc) {
        while (menuKey.consumeClick()) mc.setScreen(new MenuScreen());
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            breachSlot = -1;
            breachSelectedSlot = -1;
            breachBackIn = -1;
            return;
        }
        if (breachBackIn >= 0 && --breachBackIn < 0) {
            restoreBreachSlot(mc);
        }
        if (swapBackIn >= 0 && prevSlot < 0) swapBackIn = -1;
        boolean holdMace = !mc.player.onGround() && playerNear(mc, cfg.preSwapRange);
        if (swapBackIn >= 0 && !holdMace && --swapBackIn < 0) {
            restoreAutoMaceSlot(mc);
        }
        if (cfg.critAssist) critAssist(mc);
        if (mc.screen != null) return;
        if (elytraLock > 0) elytraLock--;
        boolean p = down(mc, cfg.pearlKey);
        boolean e = down(mc, cfg.elytraKey);
        boolean w = down(mc, cfg.windKey);
        if (queue.isEmpty() && macroWait <= 0) {
            if (p && !pearlWas) pearlCatch(mc);
            else if (e && !elytraWas && elytraLock == 0) elytraSwap(mc);
            else if (w && !windWas) windJump(mc);
        }
        pearlWas = p;
        elytraWas = e;
        windWas = w;
        if (macroWait > 0 && --macroWait > 0) return;
        Step s = queue.peek();
        if (s != null) {
            if (s.until() != null && !s.until().test(mc) && holdTicks++ < s.timeout()) return;
            holdTicks = 0;
            queue.poll();
            s.run().accept(mc);
            macroWait = s.waitAfter();
            return;
        }
        if (!cfg.enabled) return;
        autoMace(mc);
    }
    private void restoreAutoMaceSlot(Minecraft mc) {
        if (mc.player != null && prevSlot >= 0) {
            // Restore only if Auto Mace still owns the selected slot.
            // A manual hotbar change always takes priority.
            if (autoMaceSelectedSlot >= 0
                    && mc.player.getInventory().selected == autoMaceSelectedSlot) {
                selectAndSync(mc.player, prevSlot);
            }
        }
        prevSlot = -1;
        autoMaceSelectedSlot = -1;
        swapBackIn = -1;
    }

    private void autoMace(Minecraft mc) {
        Player player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null || !player.isAlive()) return;

        boolean falling = player.fallDistance >= cfg.minFall
                && !player.onGround()
                && !player.isFallFlying();

        if (falling && cfg.aimAssist
                && (player.getMainHandItem().is(Items.MACE) || findHotbar(mc, Items.MACE) >= 0)) {
            aim(mc);
        }

        boolean fast = !player.onGround() && player.getDeltaMovement().y < -1.2;
        LivingEntity target = null;

        // Keep the original crosshair-based target selection, but validate the
        // entity before using it.
        if (falling && mc.hitResult instanceof EntityHitResult hit
                && hit.getEntity() instanceof LivingEntity living
                && living.isAlive()
                && living.invulnerableTime <= 10
                && (!cfg.playersOnly || living instanceof Player)) {
            target = living;
        }

        boolean wantMace = target != null
                || (!player.onGround() && cfg.preSwap
                    && playerNear(mc, cfg.preSwapRange
                        + (fast ? -player.getDeltaMovement().y * 3 : 0)));

        if (!wantMace) {
            delay = -1;
            scheduleBack();
            return;
        }

        swapBackIn = -1;
        int maceSlot = findHotbar(mc, Items.MACE);
        if (maceSlot < 0) {
            delay = -1;
            return;
        }

        Inventory inventory = player.getInventory();
        if (inventory.selected != maceSlot) {
            if (!cfg.autoSwap) return;
            if (cfg.swapBack && prevSlot < 0) {
                prevSlot = inventory.selected;
            }
            selectAndSync(player, maceSlot);
            autoMaceSelectedSlot = maceSlot;
        } else if (autoMaceSelectedSlot < 0 && prevSlot >= 0) {
            autoMaceSelectedSlot = maceSlot;
        }

        if (target == null) {
            delay = -1;
            return;
        }

        if (delay < 0) {
            int min = Mth.clamp(cfg.minDelay, 0, 20);
            int max = Mth.clamp(cfg.maxDelay, min, 20);
            delay = fast ? 0 : min + rng.nextInt(max - min + 1);
        }
        if (delay-- > 0) return;

        // Re-check immediately before attacking: the target may have moved,
        // died, or stopped being the entity under the crosshair during delay.
        if (!target.isAlive()
                || !(mc.hitResult instanceof EntityHitResult currentHit)
                || currentHit.getEntity() != target
                || !player.getMainHandItem().is(Items.MACE)) {
            delay = -1;
            return;
        }

        mc.gameMode.attack(player, target);
        player.swing(InteractionHand.MAIN_HAND);
        delay = -1;
        scheduleBack();
    }
    private Player aimTarget;
    private double aox, aoy, aoz;
    private float aimNoise = 1f;
    private void aim(Minecraft mc) {
        Player me = mc.player;
        Vec3 eye = me.getEyePosition();
        float cy = me.getYRot(), cp = me.getXRot();
        Player bp = null;
        double best = cfg.aimFov;
        for (Player p : mc.level.players()) {
            if (p == me || !p.isAlive() || p.isSpectator() || me.distanceTo(p) > cfg.aimRange) continue;
            Vec3 d = p.position().add(0, p.getBbHeight() * 0.6, 0).subtract(eye);
            float yaw = (float) (Mth.atan2(d.z, d.x) * 180.0 / Math.PI) - 90f;
            float pitch = (float) -(Mth.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)) * 180.0 / Math.PI);
            double ang = Math.hypot(Mth.wrapDegrees(yaw - cy), pitch - cp);
            if (ang < best) { best = ang; bp = p; }
        }
        if (bp == null || best < 2.0) return;
        if (mc.hitResult instanceof EntityHitResult eh && eh.getEntity() instanceof Player) return;
        if (bp != aimTarget) {
            aimTarget = bp;
            aox = (rng.nextDouble() - 0.5) * bp.getBbWidth() * 0.5;
            aoz = (rng.nextDouble() - 0.5) * bp.getBbWidth() * 0.5;
            aoy = bp.getBbHeight() * (0.45 + rng.nextDouble() * 0.4);
        }
        Vec3 d = bp.position().add(aox, aoy, aoz).subtract(eye);
        float yaw = (float) (Mth.atan2(d.z, d.x) * 180.0 / Math.PI) - 90f;
        float pitch = (float) -(Mth.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)) * 180.0 / Math.PI);
        float dy = Mth.wrapDegrees(yaw - cy), dp = pitch - cp;
        aimNoise += (0.6f + rng.nextFloat() * 0.8f - aimNoise) * 0.1f;
        float max = cfg.aimSpeed * (me.getDeltaMovement().y < -1.2 ? 2f : 1f);
        float k = (cfg.aimStrength <= 0 ? 50 : Math.min(cfg.aimStrength, 100)) / 50f;
        float sy = Mth.clamp(dy * 0.25f * k * aimNoise, -max, max);
        float sp = Mth.clamp(dp * 0.15f * k * aimNoise, -max, max);
        double f = mc.options.sensitivity().get() * 0.6 + 0.2;
        float step = (float) (f * f * f * 8.0 * 0.15);
        sy = Math.round(sy / step) * step;
        sp = Math.round(sp / step) * step;
        if (sy == 0f && sp == 0f) return;
        float np = Mth.clamp(cp + sp, -90f, 90f);
        me.setYRot(cy + sy);
        me.setXRot(np);
        me.yRotO += sy;
        me.xRotO += np - cp;
    }
    private boolean playerNear(Minecraft mc, double range) {
        for (Player p : mc.level.players()) {
            if (p == mc.player || !p.isAlive() || p.isSpectator()) continue;
            if (mc.player.distanceToSqr(p) <= range * range) return true;
        }
        return false;
    }
    private void scheduleBack() {
        if (prevSlot >= 0 && swapBackIn < 0) swapBackIn = 3 + rng.nextInt(4);
    }
    private void enqueue(Consumer<Minecraft> run, int waitAfter) {
        queue.add(new Step(run, waitAfter, null, 0));
    }
    private void enqueueUntil(Predicate<Minecraft> until, int timeout, Consumer<Minecraft> run, int waitAfter) {
        queue.add(new Step(run, waitAfter, until, timeout));
    }
    private void critAssist(Minecraft mc) {
        Player pl = mc.player;
        boolean ready = !pl.onGround() && pl.fallDistance > 0 && pl.getDeltaMovement().y < 0
                && (pl.getMainHandItem().is(Items.MACE) || pl.getMainHandItem().is(ItemTags.SWORDS))
                && mc.hitResult instanceof EntityHitResult eh && eh.getEntity() instanceof Player;
        if (ready && pl.isSprinting()) {
            pl.setSprinting(false);
            mc.options.keySprint.setDown(false);
            critReleased = true;
        } else if (critReleased && pl.onGround()) {
            mc.options.keySprint.setDown(down(mc, KeyBindingHelper.getBoundKeyOf(mc.options.keySprint).getValue()));
            critReleased = false;
        }
    }
    private boolean down(Minecraft mc, int key) {
        return key > 0 && InputConstants.isKeyDown(mc.getWindow().getWindow(), key);
    }
    private int findHotbar(Minecraft mc, Item item) {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getItem(i).is(item)) return i;
        }
        return -1;
    }
    private void select(Minecraft mc, int slot) {
        mc.player.getInventory().selected = slot;
    }
    private void use(Minecraft mc) {
        mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
        mc.player.swing(InteractionHand.MAIN_HAND);
    }
    private void pearlCatch(Minecraft mc) {
        int pearl = findHotbar(mc, Items.ENDER_PEARL);
        int wind = findHotbar(mc, Items.WIND_CHARGE);
        if (pearl < 0) return;
        int orig = mc.player.getInventory().selected;
        enqueue(m -> select(m, pearl), 1);
        enqueue(this::use, Math.max(1, cfg.pearlWindDelay));
        if (wind >= 0) {
            enqueue(m -> select(m, wind), 1);
            enqueue(this::use, 1);
        }
        enqueue(m -> select(m, orig), 0);
    }
    private boolean isChestplate(ItemStack st) {
        return st.getItem() instanceof ArmorItem a && a.getEquipmentSlot() == EquipmentSlot.CHEST;
    }
    private boolean isUsableElytra(ItemStack st) {
        return st.is(Items.ELYTRA) && st.getDamageValue() < st.getMaxDamage() - 1;
    }
    private void elytraSwap(Minecraft mc) {
        Player pl = mc.player;
        boolean wearingElytra = pl.getItemBySlot(EquipmentSlot.CHEST).is(Items.ELYTRA);
        int hot = -1, main = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack st = pl.getInventory().getItem(i);
            boolean match = wearingElytra ? isChestplate(st) : isUsableElytra(st);
            if (!match) continue;
            if (i < 9) { hot = i; break; }
            if (main < 0) main = i;
        }
        final int orig = pl.getInventory().selected;
        if (hot >= 0) {
            final int h = hot;
            elytraLock = 8;
            enqueue(m -> select(m, h), 1);
            enqueue(this::use, 1);
            enqueue(m -> select(m, orig), 0);
        } else if (main >= 0) {
            final int src = main;
            elytraLock = 8;
            enqueue(m -> swapWithHotbar(m, src, orig), 1);
            enqueue(this::use, 1);
            enqueue(m -> swapWithHotbar(m, src, orig), 0);
        }
    }
    private void swapWithHotbar(Minecraft mc, int menuSlot, int hotbarIndex) {
        mc.gameMode.handleInventoryMouseClick(
                mc.player.inventoryMenu.containerId, menuSlot, hotbarIndex, ClickType.SWAP, mc.player);
    }
    private void windJump(Minecraft mc) {
        int wind = findHotbar(mc, Items.WIND_CHARGE);
        if (wind < 0) return;
        if (mc.player.getCooldowns().isOnCooldown(Items.WIND_CHARGE)) return;
        final int orig = mc.player.getInventory().selected;
        final float origPitch = mc.player.getXRot();
        final float tgt = cfg.windPitch;
        final boolean grounded = mc.player.onGround();
        final boolean look = cfg.windLookDown;
        final int throwDelay = Math.max(0, cfg.windThrowDelay);
        enqueue(m -> {
            select(m, wind);
            if (look) m.player.setXRot(tgt);
        }, 1);
        if (throwDelay == 0) {
            enqueue(m -> {
                if (grounded) m.options.keyJump.setDown(true);
                use(m);
            }, 1);
        } else {
            enqueue(m -> {
                if (grounded) m.options.keyJump.setDown(true);
            }, throwDelay);
            enqueue(this::use, 1);
        }
        enqueue(m -> m.options.keyJump.setDown(false), 1);
        enqueue(m -> {
            if (look) m.player.setXRot(origPitch + (tgt - origPitch) * 0.5f);
        }, 1);
        enqueue(m -> {
            if (look) m.player.setXRot(origPitch);
            select(m, orig);
        }, 0);
    }

    private static class KeyRow {
        final String name;
        final IntSupplier get;
        final IntConsumer set;
        Button button;
        KeyRow(String name, IntSupplier get, IntConsumer set) {
            this.name = name;
            this.get = get;
            this.set = set;
        }
        Component label(boolean listening) {
            if (listening) return Component.literal(name + ": > pulsa <");
            int k = get.getAsInt();
            String s = k > 0 ? InputConstants.Type.KEYSYM.getOrCreate(k).getDisplayName().getString() : "Ninguna";
            return Component.literal(name + ": " + s);
        }
    }
    public static class MenuScreen extends Screen {
        private static final int CW = 150;
        private int tab = 0;
        private int colL, colR;
        private KeyRow listening = null;
        public MenuScreen() {
            super(Component.literal("Mace Helper"));
        }
        private int px(int i) { return i % 2 == 0 ? colL : colR; }
        private int py(int i) { return 56 + (i / 2) * 22; }
        @Override
        protected void init() {
            listening = null;
            colL = width / 2 - CW - 5;
            colR = width / 2 + 5;
            Config c = cfg;
            int bw = Math.min(100, (width - 20) / 3);
            int x0 = width / 2 - (bw * 3 + 10) / 2;
            addRenderableWidget(Button.builder(Component.literal(tab == 0 ? "> Auto mace <" : "Auto mace"),
                    b -> { tab = 0; clearWidgets(); init(); }).bounds(x0, 28, bw, 20).build());
            addRenderableWidget(Button.builder(Component.literal(tab == 1 ? "> Macros <" : "Macros"),
                    b -> { tab = 1; clearWidgets(); init(); }).bounds(x0 + bw + 5, 28, bw, 20).build());
            addRenderableWidget(Button.builder(Component.literal(tab == 2 ? "> Aim <" : "Aim"),
                    b -> { tab = 2; clearWidgets(); init(); }).bounds(x0 + 2 * (bw + 5), 28, bw, 20).build());
            int i = 0;
            if (tab == 0) {
                toggle(i++, "Auto mace", () -> c.enabled, v -> c.enabled = v);
                toggle(i++, "Solo jugadores", () -> c.playersOnly, v -> c.playersOnly = v);
                toggle(i++, "Cambio auto a maza", () -> c.autoSwap, v -> c.autoSwap = v);
                toggle(i++, "Pre-cambio", () -> c.preSwap, v -> c.preSwap = v);
                toggle(i++, "Volver al slot", () -> c.swapBack, v -> c.swapBack = v);
                toggle(i++, "Breach swap", () -> c.breachSwap, v -> c.breachSwap = v);
                toggle(i++, "Critico (sin sprint)", () -> c.critAssist, v -> c.critAssist = v);
                slider(i++, "Rango pre-cambio", 3, 30, true, c.preSwapRange, v -> c.preSwapRange = v.intValue());
                slider(i++, "Caida minima", 1.0, 10.0, false, c.minFall, v -> c.minFall = v.floatValue());
                slider(i++, "Delay min", 0, 10, true, c.minDelay,
                        v -> { c.minDelay = v.intValue(); if (c.maxDelay < c.minDelay) c.maxDelay = c.minDelay; });
                slider(i++, "Delay max", 0, 10, true, c.maxDelay,
                        v -> { c.maxDelay = v.intValue(); if (c.minDelay > c.maxDelay) c.minDelay = c.maxDelay; });
            } else if (tab == 1) {
                keyRow(i++, "Pearl catch", () -> c.pearlKey, v -> c.pearlKey = v);
                keyRow(i++, "Elytra swap", () -> c.elytraKey, v -> c.elytraKey = v);
                keyRow(i++, "Wind charge", () -> c.windKey, v -> c.windKey = v);
                slider(i++, "Delay pearl-wind", 1, 20, true, c.pearlWindDelay, v -> c.pearlWindDelay = v.intValue());
                toggle(i++, "Wind: mirar abajo", () -> c.windLookDown, v -> c.windLookDown = v);
                slider(i++, "Wind angulo", 45, 90, true, c.windPitch, v -> c.windPitch = v.intValue());
                slider(i++, "Wind delay tiro", 0, 5, true, c.windThrowDelay, v -> c.windThrowDelay = v.intValue());
            } else {
                toggle(i++, "Aim assist", () -> c.aimAssist, v -> c.aimAssist = v);
                slider(i++, "Fuerza", 10, 100, true, c.aimStrength, v -> c.aimStrength = v.intValue());
                slider(i++, "Velocidad", 2, 30, true, c.aimSpeed, v -> c.aimSpeed = v.intValue());
                slider(i++, "FOV", 10, 120, true, c.aimFov, v -> c.aimFov = v.intValue());
                slider(i++, "Rango", 3, 8, true, c.aimRange, v -> c.aimRange = v.intValue());
            }
            addRenderableWidget(Button.builder(Component.literal("Listo"), b -> onClose())
                    .bounds(width / 2 - 75, height - 26, 150, 20).build());
        }
        private void toggle(int idx, String name, BooleanSupplier get, Consumer<Boolean> set) {
            addRenderableWidget(Button.builder(label(name, get.getAsBoolean()), b -> {
                set.accept(!get.getAsBoolean());
                b.setMessage(label(name, get.getAsBoolean()));
            }).bounds(px(idx), py(idx), CW, 20).build());
        }
        private static Component label(String name, boolean v) {
            return Component.literal(name + ": " + (v ? "ON" : "OFF"));
        }
        private void slider(int idx, String name, double min, double max, boolean integer,
                            double cur, Consumer<Double> setter) {
            addRenderableWidget(new Slider(px(idx), py(idx), CW, name, min, max, integer, cur, setter));
        }
        private void keyRow(int idx, String name, IntSupplier get, IntConsumer set) {
            KeyRow row = new KeyRow(name, get, set);
            row.button = Button.builder(row.label(false), b -> {
                if (listening != null) listening.button.setMessage(listening.label(false));
                listening = row;
                row.button.setMessage(row.label(true));
            }).bounds(px(idx), py(idx), CW, 20).build();
            addRenderableWidget(row.button);
        }
        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            if (listening != null) {
                listening.set.accept(keyCode == GLFW.GLFW_KEY_ESCAPE ? -1 : keyCode);
                listening.button.setMessage(listening.label(false));
                listening = null;
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
        @Override
        public void render(GuiGraphics g, int mx, int my, float delta) {
            super.render(g, mx, my, delta);
            g.drawCenteredString(font, title, width / 2, 12, 0xFFFFFF);
            if (tab == 1) {
                g.drawCenteredString(font,
                        Component.literal("Click en una tecla y pulsa la nueva (Esc = quitar)"),
                        width / 2, height - 42, 0xAAAAAA);
            }
        }
        @Override
        public void onClose() {
            cfg.save();
            super.onClose();
        }
    }
    private static class Slider extends AbstractSliderButton {
        private final String name;
        private final double min, max;
        private final boolean integer;
        private final Consumer<Double> setter;
        Slider(int x, int y, int w, String name, double min, double max,
               boolean integer, double cur, Consumer<Double> setter) {
            super(x, y, w, 20, Component.empty(), (cur - min) / (max - min));
            this.name = name;
            this.min = min;
            this.max = max;
            this.integer = integer;
            this.setter = setter;
            updateMessage();
        }
        private double real() {
            double v = min + value * (max - min);
            return integer ? Math.round(v) : Math.round(v * 10) / 10.0;
        }
        @Override
        protected void updateMessage() {
            double r = real();
            setMessage(Component.literal(name + ": " + (integer ? String.valueOf((int) r) : String.valueOf(r))));
        }
        @Override
        protected void applyValue() {
            setter.accept(real());
        }
    }
}
