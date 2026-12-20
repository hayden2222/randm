package com.example.powers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;

/**
 * Server-side only. Every time someone joins they get a random power
 * AND a matching drawback. Everything is re-applied every few seconds,
 * so it survives death, milk, etc.
 */
public class RandomPowersMod implements ModInitializer {

    private record Power(
            String name,
            String upside,
            List<Holder<MobEffect>> buffs, int buffAmp,
            String downside,
            List<Holder<MobEffect>> debuffs, int debuffAmp) {}

    private final Random random = new Random();
    private final List<Power> powers = new ArrayList<>();
    private final Map<UUID, Power> assigned = new HashMap<>();
    private int tickCounter = 0;

    @Override
    public void onInitialize() {
        powers.add(new Power("Speedster",
                "You're way faster than everyone.", List.of(MobEffects.SPEED), 2,
                "Your punches are weak.", List.of(MobEffects.WEAKNESS), 0));

        powers.add(new Power("Kangaroo",
                "Huge jumps and soft landings.", List.of(MobEffects.JUMP_BOOST, MobEffects.SLOW_FALLING), 3,
                "All that bouncing makes you starving.", List.of(MobEffects.HUNGER), 1));

        powers.add(new Power("Tank",
                "Extra hearts and damage resistance.", List.of(MobEffects.HEALTH_BOOST, MobEffects.RESISTANCE), 2,
                "You move like a boulder.", List.of(MobEffects.SLOWNESS), 0));

        powers.add(new Power("Cat Eyes",
                "You see perfectly in the dark.", List.of(MobEffects.NIGHT_VISION), 0,
                "Paws can't hold a pickaxe well.", List.of(MobEffects.MINING_FATIGUE), 0));

        powers.add(new Power("Aquaman",
                "Breathe underwater and swim like a dolphin.", List.of(MobEffects.WATER_BREATHING, MobEffects.DOLPHINS_GRACE), 0,
                "Dry land makes you weak.", List.of(MobEffects.WEAKNESS), 1));

        powers.add(new Power("Fire Walker",
                "Fire and lava can't hurt you.", List.of(MobEffects.FIRE_RESISTANCE), 0,
                "Being this hot burns calories.", List.of(MobEffects.HUNGER), 0));

        powers.add(new Power("Hulk",
                "Hit hard and mine fast.", List.of(MobEffects.STRENGTH, MobEffects.HASTE), 1,
                "HULK HUNGRY. HULK ALWAYS HUNGRY.", List.of(MobEffects.HUNGER), 2));

        powers.add(new Power("Wolverine",
                "You heal constantly.", List.of(MobEffects.REGENERATION), 1,
                "Healing takes all your strength.", List.of(MobEffects.WEAKNESS), 1));

        powers.add(new Power("Ghost",
                "Nobody can see you.", List.of(MobEffects.INVISIBILITY), 0,
                "You're haunted by gloom. Your vision keeps fading to dark.", List.of(MobEffects.DARKNESS), 0));

        powers.add(new Power("Lucky Charm",
                "Better loot luck.", List.of(MobEffects.LUCK), 2,
                "Luck has no time for hard work.", List.of(MobEffects.MINING_FATIGUE), 1));

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer player = handler.getPlayer();
            Power power = powers.get(random.nextInt(powers.size()));
            assigned.put(player.getUUID(), power);
            apply(player, power);

            player.sendSystemMessage(Component.literal(
                    "\u00a76\u00a7lYOUR POWER: \u00a7r\u00a7e" + power.name()));
            player.sendSystemMessage(Component.literal(
                    "\u00a7a+ " + power.upside()));
            player.sendSystemMessage(Component.literal(
                    "\u00a7c- " + power.downside()));
            server.getPlayerList().broadcastSystemMessage(Component.literal(
                    "\u00a7e" + player.getName().getString() + " \u00a77joined with the power of \u00a76" + power.name()), false);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                assigned.remove(handler.getPlayer().getUUID()));

        // Re-apply every 5 seconds so powers come back after death or milk.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++tickCounter < 100) return;
            tickCounter = 0;
            for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
                Power power = assigned.get(p.getUUID());
                if (power != null) apply(p, power);
            }
        });
    }

    private static void apply(ServerPlayer player, Power power) {
        // ambient=true, visible=false: no particles or HUD clutter
        for (Holder<MobEffect> effect : power.buffs()) {
            player.addEffect(new MobEffectInstance(effect, 20 * 15, power.buffAmp(), true, false));
        }
        for (Holder<MobEffect> effect : power.debuffs()) {
            player.addEffect(new MobEffectInstance(effect, 20 * 15, power.debuffAmp(), true, false));
        }
    }
}
