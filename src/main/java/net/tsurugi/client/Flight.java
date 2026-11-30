package net.tsurugi.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.Vec3;
import net.minecraft.client.player.Input;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.tsurugi.TsurugiMod;
import net.tsurugi.net.Packets;
import net.tsurugi.suit.TsurugiSuit;

/**
 * The Tsurugi's own flight. It does NOT use the vanilla elytra / fall-flying state at all (no elytra pose, no
 * hitbox change, no vanilla glide checks), so nothing in vanilla can fight it. It only borrows the elytra's
 * physics: dive to gain speed, pull up to turn speed into height, drag, gravity.
 *
 * The client runs the physics (like normal player movement) and tells the server when flight starts; the server
 * ends it again on landing / water / no power.
 */
@EventBusSubscriber(modid = TsurugiMod.MOD_ID, value = Dist.CLIENT)
public final class Flight {
    private static final double BOOST_ACCEL = 0.12;
    private static final double BOOST_SPEED = 2.0;
    private static final double MAX_SPEED = 4.5;

    /**
     * While flying the suit uses the small 0.6 x 0.6 hitbox (vanilla's FALL_FLYING pose, set on its own without the
     * elytra flag), so you fit through 1-wide shafts. The server sets the same pose, so both sides agree.
     */
    public static final double BOX_CENTER = 0.3 * TsurugiSuit.MODEL_SCALE;
    /** Height of the middle of the drawn (1.2x) player model above its feet. */
    public static final double MODEL_CENTER = 0.9 * TsurugiSuit.MODEL_SCALE;

    private static boolean flying = false;
    private static boolean fresh = false;
    private static boolean boosting = false;
    private static int cooldown = 0;

    private Flight() {}

    public static boolean isFlying() {
        return flying;
    }

    /** Is this player flying, as seen from this client? */
    public static boolean isFlying(Entity e) {
        if (e == Minecraft.getInstance().player) return flying;
        return ClientOrient.isFlying(e.getId());
    }

    public static void setBoosting(boolean on) {
        boosting = on;
    }

    private static boolean canFly(LocalPlayer p) {
        return TsurugiSuit.isPiloting(p) && TsurugiSuit.hasPower(p) && !p.onGround() && !p.isInWater()
                && !p.isPassenger() && !p.onClimbable() && !p.getAbilities().flying
                && !p.hasEffect(MobEffects.LEVITATION);
    }

    /** Once per client tick: start flight on a second jump or the boost key while airborne; end it on landing etc. */
    public static void update(LocalPlayer p, boolean jumpEdge, boolean wantBoost) {
        if (cooldown > 0) cooldown--;
        boolean can = canFly(p);
        if (flying && !can) {
            flying = false;
        } else if (!flying && can && cooldown == 0 && (jumpEdge || wantBoost)) {
            flying = true;
            fresh = true;
            cooldown = 5;
            PacketDistributor.sendToServer(new Packets.Glide());
        }
    }

    public static void reset() {
        flying = false;
        boosting = false;
    }

    /** Start of the local player's tick: set the velocity vanilla will then move us by. */
    private static void step(LocalPlayer p) {
        if (!flying) return;
        Vec3 act = p.getDeltaMovement();
        double vx;
        double vy;
        double vz;
        if (fresh) {
            vx = act.x;
            vy = act.y;
            vz = act.z;
            fresh = false;
        } else {
            // undo what vanilla's own air friction and gravity did to last tick's velocity (collisions stay zeroed)
            vx = act.x / 0.91;
            vz = act.z / 0.91;
            vy = p.verticalCollision ? 0.0 : act.y / 0.98 + 0.08;
        }
        // elytra drag
        vx *= 0.99;
        vy *= 0.98;
        vz *= 0.99;

        // elytra lift / dive physics
        Vec3 look = p.getLookAngle();
        double pitch = p.getXRot() * Mth.DEG_TO_RAD;
        double hLook = Math.sqrt(look.x * look.x + look.z * look.z);
        double hSpeed = Math.sqrt(vx * vx + vz * vz);
        double cos2 = Mth.square(Math.cos(pitch));
        vy += 0.08 * (-1.0 + cos2 * 0.75);
        if (vy < 0.0 && hLook > 0.0) {
            double d = vy * -0.1 * cos2;
            vx += look.x * d / hLook;
            vy += d;
            vz += look.z * d / hLook;
        }
        if (pitch < 0.0 && hLook > 0.0) {
            double d = hSpeed * -Math.sin(pitch) * 0.04;
            vx += -look.x * d / hLook;
            vy += d * 3.2;
            vz += -look.z * d / hLook;
        }
        if (hLook > 0.0) {
            vx += (look.x / hLook * hSpeed - vx) * 0.1;
            vz += (look.z / hLook * hSpeed - vz) * 0.1;
        }

        // thrusters: push along the view until you are doing BOOST_SPEED that way (a dive can already be faster)
        if (boosting && TsurugiSuit.hasPower(p)) {
            double along = vx * look.x + vy * look.y + vz * look.z;
            if (along < BOOST_SPEED) {
                double a = Math.min(BOOST_ACCEL, BOOST_SPEED - along);
                vx += look.x * a;
                vy += look.y * a;
                vz += look.z * a;
            }
        }

        double len = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (len > MAX_SPEED) {
            double s = MAX_SPEED / len;
            vx *= s;
            vy *= s;
            vz *= s;
        }
        p.setDeltaMovement(vx, vy, vz);
        p.fallDistance = 0.0F;
    }

    @SubscribeEvent
    public static void onPlayerTick(PlayerTickEvent.Pre e) {
        if (e.getEntity() instanceof LocalPlayer p && p == Minecraft.getInstance().player) step(p);
    }

    /** After vanilla has picked this tick's pose, keep the small flight hitbox. */
    @SubscribeEvent
    public static void onPlayerTickPost(PlayerTickEvent.Post e) {
        if (flying && e.getEntity() instanceof LocalPlayer p && p == Minecraft.getInstance().player) {
            p.setPose(Pose.FALL_FLYING);
        }
    }

    /** No air steering with WASD while flying (like an elytra); the view steers. */
    @SubscribeEvent
    public static void onInput(MovementInputUpdateEvent e) {
        if (!flying) return;
        Input in = e.getInput();
        in.forwardImpulse = 0.0F;
        in.leftImpulse = 0.0F;
        in.up = false;
        in.down = false;
        in.left = false;
        in.right = false;
        in.jumping = false;
        in.shiftKeyDown = false;
    }
}
