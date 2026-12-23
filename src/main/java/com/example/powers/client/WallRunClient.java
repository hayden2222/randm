package com.example.powers.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;

import java.util.HashMap;
import java.util.Map;

/** Works out who is running up a wall, so they can be drawn with their feet on it. */
public class WallRunClient implements ClientModInitializer {
    private static final Map<Integer, Integer> CLIMB_TICKS = new HashMap<>();

    public static boolean isWallRunning(int entityId) {
        return CLIMB_TICKS.getOrDefault(entityId, 0) >= 5;
    }

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft client) {
        if (client.level == null || client.player == null) {
            CLIMB_TICKS.clear();
            return;
        }
        for (Player p : client.level.players()) {
            // Rising fast against a wall for several ticks in a row. A normal jump is too short.
            boolean climbing = p.getY() - p.yo > 0.3 && !p.isInWater() && !p.onClimbable()
                    && !p.getAbilities().flying && facingWall(p);
            if (climbing) CLIMB_TICKS.merge(p.getId(), 1, Integer::sum);
            else CLIMB_TICKS.remove(p.getId());
        }
        // Gently tilt your own view up the wall.
        Player me = client.player;
        if (isWallRunning(me.getId()) && me.getXRot() > -45.0F) {
            me.setXRot(me.getXRot() + (-45.0F - me.getXRot()) * 0.15F);
        }
    }

    private boolean facingWall(Player p) {
        double yaw = Math.toRadians(p.getYRot());
        BlockPos pos = BlockPos.containing(p.getX() - Math.sin(yaw) * 0.7, p.getY() + 0.2,
                p.getZ() + Math.cos(yaw) * 0.7);
        return !p.level().getBlockState(pos).getCollisionShape(p.level(), pos).isEmpty();
    }
}
