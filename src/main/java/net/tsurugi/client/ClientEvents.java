package net.tsurugi.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.RenderPlayerEvent;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.network.PacketDistributor;
import net.tsurugi.TsurugiMod;
import net.tsurugi.item.TsurugiBladeItem;
import net.tsurugi.net.Packets;
import net.tsurugi.suit.ThreatScanner;
import net.tsurugi.suit.TsurugiSuit;

@EventBusSubscriber(modid = TsurugiMod.MOD_ID, value = Dist.CLIENT)
public final class ClientEvents {
    private static final int HISTORY = 6;
    private static final float[] YAWS = new float[HISTORY];
    private static final float[] PITCHES = new float[HISTORY];
    private static int histIdx = 0;

    private static boolean lastBoost = false;
    private static int boostResend = 0;
    private static boolean lastCannon = false;
    private static boolean jumpWasDown = false;
    /** consecutive ticks spent off the ground: the jump that left the ground must not count as a second press */
    private static int airTicks = 0;
    private static int cannonResend = 0;

    private ClientEvents() {}

    // ------------------------------------------------------------------ per-tick

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post e) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null) {
            ClientThreats.clear();
            Flight.reset();
            LocateSuggest.clear();
            return;
        }

        // remember recent mouse movement so a click can be turned into a swing direction
        YAWS[histIdx] = p.getYRot();
        PITCHES[histIdx] = p.getXRot();
        histIdx = (histIdx + 1) % HISTORY;

        while (ClientModEvents.TOGGLE.consumeClick()) {
            PacketDistributor.sendToServer(new Packets.Toggle());
        }
        while (ClientModEvents.ESP.consumeClick()) {
            ClientThreats.mode = ClientThreats.mode.next();
            p.displayClientMessage(Component.translatable(ClientThreats.mode.messageKey()), true);
            ThreatOverlay.scanChests(mc); // chest mode shows up immediately instead of after the next rescan
        }
        if (p.tickCount % 10 == 0) ThreatOverlay.scanChests(mc);

        while (ClientModEvents.STORAGE.consumeClick()) {
            if (TsurugiSuit.isPiloting(p)) PacketDistributor.sendToServer(new Packets.OpenStorage());
        }

        // jumping again while airborne starts flight (like an elytra)
        boolean jump = mc.options.keyJump.isDown() && mc.screen == null;
        airTicks = p.onGround() ? 0 : airTicks + 1;
        boolean jumpEdge = jump && !jumpWasDown && airTicks >= 2;
        jumpWasDown = jump;

        boolean want = ClientModEvents.BOOST.isDown() && mc.screen == null
                && TsurugiSuit.isPiloting(p) && TsurugiSuit.hasPower(p);
        if (want) {
            thrust(p);
        }
        Flight.setBoosting(want);
        Flight.update(p, jumpEdge, want);
        // flight camera: from take-off until you land (also while the boost key is held on the ground)
        FlyCamera.tick(p, want || Flight.isFlying());
        BoosterParticles.tick(mc, want);
        if (want != lastBoost) {
            lastBoost = want;
            boostResend = 0;
            PacketDistributor.sendToServer(new Packets.Boost(want));
        } else if (want && ++boostResend >= 3) {
            boostResend = 0;
            PacketDistributor.sendToServer(new Packets.Boost(true));
        }

        boolean fire = ClientModEvents.CANNON.isDown() && mc.screen == null
                && TsurugiSuit.isPiloting(p) && TsurugiSuit.hasPower(p);
        if (fire != lastCannon) {
            lastCannon = fire;
            cannonResend = 0;
            PacketDistributor.sendToServer(new Packets.Cannon(fire));
        } else if (fire && ++cannonResend >= 3) {
            cannonResend = 0;
            PacketDistributor.sendToServer(new Packets.Cannon(true));
        }
    }

    /** Boost key outside flight: launch from the ground; a simple jet in water or anywhere flight can't start. */
    private static void thrust(LocalPlayer p) {
        if (Flight.isFlying()) return; // flight applies its own thrust
        Vec3 look = p.getLookAngle();
        Vec3 v = p.getDeltaMovement();
        if (p.onGround()) {
            if (look.y < -0.3) {
                v = v.add(look.x * 0.2, 0.0, look.z * 0.2); // boosting into the floor presses you into it, no launch
            } else {
                v = v.add(look.x * 0.3, 0.9, look.z * 0.3);
            }
        } else {
            v = v.add(look.scale(0.14));
            if (v.length() > 1.4) v = v.scale(1.4 / v.length());
        }
        p.setDeltaMovement(v);
        p.fallDistance = 0;
    }

    // ------------------------------------------------------------------ slash input

    @SubscribeEvent
    public static void onAttackInput(InputEvent.InteractionKeyMappingTriggered e) {
        if (!e.isAttack()) return;
        LocalPlayer p = Minecraft.getInstance().player;
        if (p == null) return;
        var held = p.getMainHandItem();
        if (!(held.getItem() instanceof TsurugiBladeItem) || !TsurugiSuit.isPiloting(p)
                || !TsurugiSuit.hasPower(p)) {
            return; // out of power / not suited: behave like a normal heavy sword
        }
        e.setCanceled(true);
        e.setSwingHand(false);
        if (p.getCooldowns().isOnCooldown(held.getItem())) return;
        p.swing(InteractionHand.MAIN_HAND);
        PacketDistributor.sendToServer(new Packets.Slash(swingAngle(p)));
    }

    /** Direction of the mouse flick over the last few ticks: 0 = horizontal, 90 = vertical, else diagonal. */
    private static int swingAngle(LocalPlayer p) {
        float dYaw = Mth.wrapDegrees(p.getYRot() - YAWS[histIdx]);
        float dPitch = p.getXRot() - PITCHES[histIdx];
        float sx = dYaw;
        float sy = -dPitch; // mouse up = looking up = positive
        if (Math.hypot(sx, sy) < 2.0) {
            return 135; // no flick: classic diagonal downward cut
        }
        return (int) Math.round(Math.toDegrees(Math.atan2(sy, sx)));
    }

    // ------------------------------------------------------------------ threat outlines

    @SubscribeEvent
    public static void onRender(RenderLevelStageEvent e) {
        if (e.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return;
        ThreatOverlay.capture(e.getCamera(), e.getPartialTick().getGameTimeDeltaPartialTick(false));
    }

    /** Outlines are drawn on the HUD layer (screen space), so they always overlay walls. */
    @SubscribeEvent
    public static void onGuiPre(RenderGuiEvent.Pre e) {
        ThreatOverlay.draw(e.getGuiGraphics());
    }
}
