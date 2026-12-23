package com.example.elytratest;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.decoration.ArmorStandEntity;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class ElytraTestClient implements ClientModInitializer {
    public static Config config;

    @Override
    public void onInitializeClient() {
        config = Config.load();
        // Runs before the rocket is consumed
        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world.isClient && player.isGliding()
                    && player.getStackInHand(hand).isOf(Items.FIREWORK_ROCKET)) {
                FlightController.onRocket();
            }
            return ActionResult.PASS;
        });
        KeyBinding key = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.elytratest.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, "category.elytratest"));

        ClientTickEvents.START_CLIENT_TICK.register(client -> {
            while (key.wasPressed()) toggle();
            FlightController.tick(client);
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                literal("elytratest")
                        .then(literal("toggle").executes(ctx -> { toggle(); return 1; }))
                        .then(literal("reload").executes(ctx -> {
                            config = Config.load();
                            FlightController.stop(MinecraftClient.getInstance());
                            message("Config reloaded");
                            return 1;
                        }))));
    }

    private static void toggle() {
        config.enabled = !config.enabled;
        config.save();
        if (!config.enabled) FlightController.stop(MinecraftClient.getInstance());
        message("Elytra Test: " + (config.enabled ? "ON" : "OFF"));
    }

    static void message(String text) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) client.player.sendMessage(Text.literal(text), true);
    }

    public static class Config {
        public boolean enabled = false;
        public double minRange = 12.0;
        public double maxRange = 24.0;
        public float coneAngle = 70.0f;      // total cone width in degrees
        public float smoothing = 0.35f;      // fraction of remaining angle per tick
        public float maxTurnPerTick = 12.0f; // degrees
        public double switchDistance = 5.0;
        public double attackDistance = 3.5;  // also capped by the vanilla reach
        public double passSide = 4.0;
        public double passForward = 8.0;
        public int passTicks = 15;
        public boolean restoreSlot = true;

        private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
        private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("elytratest.json");

        public static Config load() {
            Config c = new Config();
            try {
                if (Files.exists(FILE)) {
                    Config read = GSON.fromJson(Files.readString(FILE), Config.class);
                    if (read != null) c = read;
                } else {
                    c.save();
                }
            } catch (IOException | RuntimeException e) {
                System.err.println("[elytratest] config read failed: " + e);
            }
            c.minRange = MathHelper.clamp(c.minRange, 0.0, 64.0);
            c.maxRange = MathHelper.clamp(c.maxRange, c.minRange, 64.0);
            c.smoothing = MathHelper.clamp(c.smoothing, 0.05f, 1.0f);
            c.maxTurnPerTick = MathHelper.clamp(c.maxTurnPerTick, 1.0f, 45.0f);
            return c;
        }

        public void save() {
            try {
                Files.writeString(FILE, GSON.toJson(this));
            } catch (IOException e) {
                System.err.println("[elytratest] config write failed: " + e);
            }
        }
    }

    public static final class FlightController {
        private enum Phase { IDLE, APPROACH, PASS }

        private static Phase phase = Phase.IDLE;
        private static LivingEntity target;
        private static Vec3d passPoint;
        private static int ticks;
        private static double closest;
        private static int previousSlot = -1;
        private static int swordSlot = -1;

        private static boolean allowed(MinecraftClient client) {
            return true;
        }

        public static void onRocket() {
            MinecraftClient client = MinecraftClient.getInstance();
            if (!ElytraTestClient.config.enabled || client.player == null || client.world == null) return;
            if (!allowed(client)) {
                ElytraTestClient.message("Elytra Test works in single player only");
                return;
            }
            stop(client);
            target = findTarget(client);
            if (target == null) {
                ElytraTestClient.message("No target");
                return;
            }
            phase = Phase.APPROACH;
            closest = Double.MAX_VALUE;
            ticks = 0;
        }

        private static LivingEntity findTarget(MinecraftClient client) {
            Config c = ElytraTestClient.config;
            ClientPlayerEntity player = client.player;
            Vec3d eye = player.getEyePos();
            Vec3d look = player.getRotationVec(1.0f);
            double minDot = Math.cos(Math.toRadians(c.coneAngle / 2.0));
            LivingEntity best = null;
            double bestDistance = Double.MAX_VALUE;

            for (Entity entity : client.world.getEntities()) {
                if (!(entity instanceof LivingEntity living) || !living.isAlive()) continue;
                if (living instanceof ArmorStandEntity) continue;
                Vec3d to = living.getBoundingBox().getCenter().subtract(eye);
                double distance = to.length();
                if (distance < c.minRange || distance > c.maxRange || distance >= bestDistance) continue;
                if (to.normalize().dotProduct(look) < minDot || !player.canSee(living)) continue;
                best = living;
                bestDistance = distance;
            }
            return best;
        }

        public static void tick(MinecraftClient client) {
            if (phase == Phase.IDLE) return;
            ClientPlayerEntity player = client.player;
            if (player == null || client.world == null || client.interactionManager == null
                    || !allowed(client) || !player.isAlive() || !player.isGliding()
                    || target == null || target.getWorld() != player.getWorld()) {
                stop(client);
                return;
            }
            if (client.currentScreen != null) return;
            ticks++;

            if (phase == Phase.PASS) {
                aim(player, passPoint);
                if (ticks >= ElytraTestClient.config.passTicks
                        || player.getEyePos().distanceTo(passPoint) < 2.0) stop(client);
                return;
            }

            if (!target.isAlive() || target.isRemoved() || ticks > 100 || !player.canSee(target)) {
                stop(client);
                return;
            }
            Config c = ElytraTestClient.config;
            aim(player, target.getBoundingBox().getCenter());
            double distance = Math.sqrt(target.getBoundingBox().squaredMagnitude(player.getEyePos()));
            closest = Math.min(closest, distance);

            if (distance <= c.switchDistance) selectSword(player);

            if (distance <= Math.min(c.attackDistance, player.getEntityInteractionRange())) {
                if (selectSword(player)) {
                    client.interactionManager.attackEntity(player, target); // syncs the slot first
                    player.swingHand(Hand.MAIN_HAND);
                } else {
                    ElytraTestClient.message("No sword in hotbar");
                }
                startPass(player);
            } else if (closest < 8.0 && distance > closest + 2.0) {
                startPass(player); // missed, fly on
            }
        }

        private static boolean selectSword(ClientPlayerEntity player) {
            if (player.getMainHandStack().isIn(ItemTags.SWORDS)) return true;
            for (int slot = 0; slot < 9; slot++) {
                if (player.getInventory().getStack(slot).isIn(ItemTags.SWORDS)) {
                    previousSlot = player.getInventory().selectedSlot;
                    swordSlot = slot;
                    player.getInventory().selectedSlot = slot;
                    return true;
                }
            }
            return false;
        }

        private static void startPass(ClientPlayerEntity player) {
            Config c = ElytraTestClient.config;
            Vec3d center = target.getBoundingBox().getCenter();
            Vec3d forward = center.subtract(player.getEyePos()).multiply(1, 0, 1);
            forward = forward.lengthSquared() < 1.0e-4
                    ? Vec3d.fromPolar(0, player.getYaw()) : forward.normalize();
            Vec3d side = new Vec3d(-forward.z, 0, forward.x);
            // keep drifting to the side we are already heading for
            if (side.dotProduct(player.getVelocity()) < 0) side = side.multiply(-1);
            passPoint = center.add(forward.multiply(c.passForward))
                    .add(side.multiply(c.passSide))
                    .add(0, 2.0, 0);
            phase = Phase.PASS;
            ticks = 0;
        }

        private static void aim(ClientPlayerEntity player, Vec3d point) {
            Config c = ElytraTestClient.config;
            Vec3d d = point.subtract(player.getEyePos());
            float yaw = (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90.0f;
            float pitch = (float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z)));
            float yawStep = MathHelper.clamp(MathHelper.wrapDegrees(yaw - player.getYaw()) * c.smoothing,
                    -c.maxTurnPerTick, c.maxTurnPerTick);
            float pitchStep = MathHelper.clamp((pitch - player.getPitch()) * c.smoothing,
                    -c.maxTurnPerTick, c.maxTurnPerTick);
            player.setYaw(player.getYaw() + yawStep);
            player.setPitch(MathHelper.clamp(player.getPitch() + pitchStep, -90.0f, 90.0f));
        }

        public static void stop(MinecraftClient client) {
            if (ElytraTestClient.config.restoreSlot && client.player != null && previousSlot >= 0
                    && client.player.getInventory().selectedSlot == swordSlot) {
                client.player.getInventory().selectedSlot = previousSlot;
            }
            previousSlot = swordSlot = -1;
            phase = Phase.IDLE;
            target = null;
            passPoint = null;
        }
    }
}

