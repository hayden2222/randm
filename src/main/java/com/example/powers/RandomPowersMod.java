package com.example.powers;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;

/**
 * Server-side only.
 *  - Everyone gets a random power + matching drawback the first time they join.
 *  - Powers are SAVED, so you keep the same power when you rejoin.
 *  - Operators can /power reroll and /power set.
 *  - Ghosts are fully invisible: armor slips off them so it can't give them away.
 */
public class RandomPowersMod implements ModInitializer {

    private record Power(
            String id,
            String name,
            String upside,
            List<Holder<MobEffect>> buffs, int buffAmp,
            String downside,
            List<Holder<MobEffect>> debuffs, int debuffAmp) {}

    private static final class State {
        String powerId;
    }

    private final Random random = new Random();
    private final Map<String, Power> powers = new LinkedHashMap<>();
    private final Map<UUID, State> states = new HashMap<>();
    private Path saveFile;
    private int tickCounter = 0;
    private int ghostCounter = 0;

    // ------------------------------------------------------------------ setup

    @Override
    public void onInitialize() {
        registerPowers();

        saveFile = FabricLoader.getInstance().getConfigDir().resolve("random_powers.properties");
        load();

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer player = handler.getPlayer();
            State state = states.get(player.getUUID());
            boolean returning = state != null && powers.containsKey(state.powerId);
            if (!returning) {
                state = new State();
                state.powerId = randomPower(null).id();
                states.put(player.getUUID(), state);
                save();
            }
            Power power = powers.get(state.powerId);
            apply(player, power);
            announce(player, power, returning);
            server.getPlayerList().broadcastSystemMessage(Component.literal(
                    "\u00a7e" + player.getName().getString() + " \u00a77joined with the power of \u00a76" + power.name()), false);
        });

        // Re-apply every 5 seconds so powers come back after death or milk.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++tickCounter < 100) return;
            tickCounter = 0;
            for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
                State state = states.get(p.getUUID());
                if (state == null) continue;
                Power power = powers.get(state.powerId);
                if (power != null) apply(p, power);
            }
        });

        // Ghosts: armor can't stay on, otherwise it floats around visibly.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ghostCounter < 10) return;
            ghostCounter = 0;
            for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
                State state = states.get(p.getUUID());
                if (state != null && state.powerId.equals("ghost")) stripArmor(p);
            }
        });

        registerCommands();
    }

    // --------------------------------------------------------------- commands

    private static boolean isOp(CommandSourceStack source) {
        return source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR);
    }

    private void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(Commands.literal("power")
                        // /power  (anyone)
                        .executes(ctx -> showOwn(ctx))
                        // /power list  (anyone)
                        .then(Commands.literal("list").executes(ctx -> listPowers(ctx)))
                        // /power reroll [player]  (operators)
                        .then(Commands.literal("reroll")
                                .requires(RandomPowersMod::isOp)
                                .executes(ctx -> reroll(ctx, ctx.getSource().getPlayerOrException()))
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(ctx -> reroll(ctx, EntityArgument.getPlayer(ctx, "player")))))
                        // /power set <player> <power>  (operators)
                        .then(Commands.literal("set")
                                .requires(RandomPowersMod::isOp)
                                .then(Commands.argument("player", EntityArgument.player())
                                        .then(Commands.argument("power", StringArgumentType.word())
                                                .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(powers.keySet(), builder))
                                                .executes(ctx -> setPower(ctx,
                                                        EntityArgument.getPlayer(ctx, "player"),
                                                        StringArgumentType.getString(ctx, "power"))))))));
    }

    private int showOwn(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        State state = states.get(p.getUUID());
        Power power = state == null ? null : powers.get(state.powerId);
        if (power == null) {
            ctx.getSource().sendFailure(Component.literal("You don't have a power yet."));
            return 0;
        }
        announce(p, power, true);
        return 1;
    }

    private int listPowers(CommandContext<CommandSourceStack> ctx) {
        StringBuilder sb = new StringBuilder("\u00a76Powers: \u00a7f");
        boolean first = true;
        for (Power power : powers.values()) {
            if (!first) sb.append("\u00a77, \u00a7f");
            sb.append(power.name());
            first = false;
        }
        ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
        return powers.size();
    }

    private int reroll(CommandContext<CommandSourceStack> ctx, ServerPlayer target) {
        State state = states.computeIfAbsent(target.getUUID(), k -> new State());
        clearEffects(target, state);
        state.powerId = randomPower(state.powerId).id();
        save();
        Power power = powers.get(state.powerId);
        apply(target, power);
        announce(target, power, false);
        ctx.getSource().sendSuccess(() -> Component.literal(
                "Rerolled " + target.getName().getString() + " into " + power.name()), true);
        return 1;
    }

    private int setPower(CommandContext<CommandSourceStack> ctx, ServerPlayer target, String id) {
        Power power = powers.get(id.toLowerCase());
        if (power == null) {
            ctx.getSource().sendFailure(Component.literal("Unknown power '" + id + "'. Use /power list."));
            return 0;
        }
        State state = states.computeIfAbsent(target.getUUID(), k -> new State());
        clearEffects(target, state);
        state.powerId = power.id();
        save();
        apply(target, power);
        announce(target, power, false);
        ctx.getSource().sendSuccess(() -> Component.literal(
                "Set " + target.getName().getString() + " to " + power.name()), true);
        return 1;
    }

    // ------------------------------------------------------------ ghost armor

    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET };

    /** Vanilla invisibility still shows armor, so Ghosts can't keep it on. */
    private static void stripArmor(ServerPlayer player) {
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            ItemStack worn = player.getItemBySlot(slot);
            if (worn.isEmpty()) continue;
            if (player.getInventory().add(worn.copy())) {
                player.setItemSlot(slot, ItemStack.EMPTY);
                player.sendSystemMessage(Component.literal(
                        "\u00a77Your armor slips off. Ghosts can't wear armor."));
            } else {
                player.sendSystemMessage(Component.literal(
                        "\u00a77Your armor can't slip off: your inventory is full! Make room so you stay invisible."));
            }
        }
    }

    // ----------------------------------------------------------- power logic

    private Power randomPower(String exceptId) {
        List<Power> all = new ArrayList<>(powers.values());
        if (exceptId != null && all.size() > 1) all.removeIf(p -> p.id().equals(exceptId));
        return all.get(random.nextInt(all.size()));
    }

    private void announce(ServerPlayer player, Power power, boolean returning) {
        player.sendSystemMessage(Component.literal(
                "\u00a76\u00a7lYOUR POWER" + (returning ? "" : " (NEW)") + ": \u00a7r\u00a7e" + power.name()));
        player.sendSystemMessage(Component.literal("\u00a7a+ " + power.upside()));
        player.sendSystemMessage(Component.literal("\u00a7c- " + power.downside()));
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

    private void clearEffects(ServerPlayer player, State state) {
        Power old = powers.get(state.powerId);
        if (old == null) return;
        for (Holder<MobEffect> effect : old.buffs()) player.removeEffect(effect);
        for (Holder<MobEffect> effect : old.debuffs()) player.removeEffect(effect);
    }

    // ---------------------------------------------------------------- saving

    private void load() {
        if (!Files.exists(saveFile)) return;
        Properties props = new Properties();
        try (Reader reader = Files.newBufferedReader(saveFile)) {
            props.load(reader);
        } catch (IOException e) {
            System.err.println("[random_powers] Could not read " + saveFile + ": " + e);
            return;
        }
        for (String key : props.stringPropertyNames()) {
            try {
                String[] parts = props.getProperty(key).split(",");
                State state = new State();
                state.powerId = parts[0];
                states.put(UUID.fromString(key), state);
            } catch (IllegalArgumentException e) {
                System.err.println("[random_powers] Skipping bad save entry: " + key);
            }
        }
    }

    private void save() {
        Properties props = new Properties();
        for (Map.Entry<UUID, State> entry : states.entrySet()) {
            props.setProperty(entry.getKey().toString(),
                    entry.getValue().powerId);
        }
        try (Writer writer = Files.newBufferedWriter(saveFile)) {
            props.store(writer, "Random Powers: player uuid = power id");
        } catch (IOException e) {
            System.err.println("[random_powers] Could not save " + saveFile + ": " + e);
        }
    }

    // ---------------------------------------------------------------- powers

    private void add(String name, String upside, List<Holder<MobEffect>> buffs, int buffAmp,
                     String downside, List<Holder<MobEffect>> debuffs, int debuffAmp) {
        String id = name.toLowerCase().replace(' ', '_');
        powers.put(id, new Power(id, name, upside, buffs, buffAmp, downside, debuffs, debuffAmp));
    }

    private void registerPowers() {
        add("Speedster", "You're way faster than everyone.", List.of(MobEffects.SPEED), 2,
                "Your punches are weak.", List.of(MobEffects.WEAKNESS), 0);

        add("Kangaroo", "Huge jumps and soft landings.", List.of(MobEffects.JUMP_BOOST, MobEffects.SLOW_FALLING), 3,
                "All that bouncing makes you starving.", List.of(MobEffects.HUNGER), 1);

        add("Tank", "Extra hearts and damage resistance.", List.of(MobEffects.HEALTH_BOOST, MobEffects.RESISTANCE), 2,
                "You move like a boulder.", List.of(MobEffects.SLOWNESS), 0);

        add("Cat Eyes", "You see perfectly in the dark.", List.of(MobEffects.NIGHT_VISION), 0,
                "Paws can't hold a pickaxe well.", List.of(MobEffects.MINING_FATIGUE), 0);

        add("Aquaman", "Breathe underwater and swim like a dolphin.", List.of(MobEffects.WATER_BREATHING, MobEffects.DOLPHINS_GRACE), 0,
                "Dry land makes you weak.", List.of(MobEffects.WEAKNESS), 1);

        add("Fire Walker", "Fire and lava can't hurt you.", List.of(MobEffects.FIRE_RESISTANCE), 0,
                "Being this hot burns calories.", List.of(MobEffects.HUNGER), 0);

        add("Hulk", "Hit hard and mine fast.", List.of(MobEffects.STRENGTH, MobEffects.HASTE), 1,
                "HULK HUNGRY. HULK ALWAYS HUNGRY.", List.of(MobEffects.HUNGER), 2);

        add("Wolverine", "You heal constantly.", List.of(MobEffects.REGENERATION), 1,
                "Healing takes all your strength.", List.of(MobEffects.WEAKNESS), 1);

        add("Ghost", "Nobody can see you, armor slips off so you stay fully invisible.", List.of(MobEffects.INVISIBILITY), 0,
                "You're haunted by gloom. Your vision keeps fading to dark.", List.of(MobEffects.DARKNESS), 0);

        add("Lucky Charm", "Better loot luck.", List.of(MobEffects.LUCK), 2,
                "Luck has no time for hard work.", List.of(MobEffects.MINING_FATIGUE), 1);

        // ---- new powers ----
        add("Cheetah", "Absurdly fast.", List.of(MobEffects.SPEED), 3,
                "Sprinting burns through your food.", List.of(MobEffects.HUNGER), 1);

        add("Rabbit", "Quick and bouncy.", List.of(MobEffects.SPEED, MobEffects.JUMP_BOOST), 1,
                "Tiny paws, tiny punches.", List.of(MobEffects.WEAKNESS), 0);

        add("Miner", "Dig like crazy and see in the dark.", List.of(MobEffects.HASTE, MobEffects.NIGHT_VISION), 2,
                "Short legs from all those caves.", List.of(MobEffects.SLOWNESS), 0);

        add("Berserker", "Hit like a truck.", List.of(MobEffects.STRENGTH), 2,
                "Rage blurs your vision.", List.of(MobEffects.NAUSEA), 0);

        add("Turtle", "Very tough and you can breathe underwater.", List.of(MobEffects.RESISTANCE, MobEffects.WATER_BREATHING), 2,
                "Very, very slow.", List.of(MobEffects.SLOWNESS), 2);

        add("Plant", "Never hungry, slowly heal.", List.of(MobEffects.SATURATION, MobEffects.REGENERATION), 0,
                "Frail and floppy.", List.of(MobEffects.WEAKNESS), 1);

        add("Phoenix", "Fireproof and you heal.", List.of(MobEffects.FIRE_RESISTANCE, MobEffects.REGENERATION), 0,
                "Wings are bad at digging.", List.of(MobEffects.MINING_FATIGUE), 0);

        add("Merchant", "Villagers give you huge discounts.", List.of(MobEffects.HERO_OF_THE_VILLAGE), 4,
                "Terrible luck with everything else.", List.of(MobEffects.UNLUCK), 2);

        add("Monk", "Balanced: a bit stronger, faster and healthier.", List.of(MobEffects.STRENGTH, MobEffects.SPEED, MobEffects.REGENERATION), 0,
                "Fasting makes you hungry.", List.of(MobEffects.HUNGER), 0);

        add("Sea Lord", "Conduit power and dolphin speed in water.", List.of(MobEffects.CONDUIT_POWER, MobEffects.DOLPHINS_GRACE), 0,
                "Landlubbers are weak.", List.of(MobEffects.WEAKNESS), 0);
    }
}
