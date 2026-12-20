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
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.resources.ResourceLocation;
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
        // Potion effects are refreshed without particles or HUD clutter.
        for (Holder<MobEffect> effect : power.buffs()) {
            player.addEffect(new MobEffectInstance(effect, 20 * 15, power.buffAmp(), true, false));
        }
        for (Holder<MobEffect> effect : power.debuffs()) {
            player.addEffect(new MobEffectInstance(effect, 20 * 15, power.debuffAmp(), true, false));
        }
        applyAttributes(player, power);
    }

    /** Direct attribute changes make each power affect the player's actual stats. */
    private static Map<Holder<Attribute>, Double> attributeProfile(String id) {
        Map<Holder<Attribute>, Double> a = new LinkedHashMap<>();
        switch (id) {
            case "speedster" -> { a.put(Attributes.MOVEMENT_SPEED, 0.16); a.put(Attributes.ATTACK_SPEED, 3.0); a.put(Attributes.ATTACK_DAMAGE, -2.0); a.put(Attributes.MAX_HEALTH, -4.0); }
            case "kangaroo" -> { a.put(Attributes.MOVEMENT_SPEED, 0.08); a.put(Attributes.MAX_HEALTH, 4.0); a.put(Attributes.KNOCKBACK_RESISTANCE, -0.25); a.put(Attributes.ATTACK_DAMAGE, -1.0); }
            case "tank" -> { a.put(Attributes.MAX_HEALTH, 40.0); a.put(Attributes.ARMOR, 16.0); a.put(Attributes.ARMOR_TOUGHNESS, 8.0); a.put(Attributes.KNOCKBACK_RESISTANCE, 0.8); a.put(Attributes.MOVEMENT_SPEED, -0.055); a.put(Attributes.ATTACK_SPEED, -1.0); }
            case "cat_eyes" -> { a.put(Attributes.MOVEMENT_SPEED, 0.04); a.put(Attributes.ATTACK_DAMAGE, 3.0); a.put(Attributes.ATTACK_SPEED, 1.5); a.put(Attributes.MAX_HEALTH, -2.0); }
            case "aquaman" -> { a.put(Attributes.MOVEMENT_SPEED, 0.04); a.put(Attributes.ATTACK_DAMAGE, 5.0); a.put(Attributes.ARMOR, 4.0); a.put(Attributes.MAX_HEALTH, -2.0); }
            case "fire_walker" -> { a.put(Attributes.ATTACK_DAMAGE, 5.0); a.put(Attributes.MOVEMENT_SPEED, 0.06); a.put(Attributes.ARMOR_TOUGHNESS, 6.0); a.put(Attributes.MAX_HEALTH, -2.0); }
            case "hulk" -> { a.put(Attributes.ATTACK_DAMAGE, 12.0); a.put(Attributes.MAX_HEALTH, 30.0); a.put(Attributes.ARMOR, 8.0); a.put(Attributes.ATTACK_SPEED, -1.5); a.put(Attributes.MOVEMENT_SPEED, -0.045); }
            case "wolverine" -> { a.put(Attributes.MAX_HEALTH, 24.0); a.put(Attributes.ARMOR, 8.0); a.put(Attributes.ATTACK_DAMAGE, 5.0); a.put(Attributes.MOVEMENT_SPEED, -0.02); }
            case "ghost" -> { a.put(Attributes.MOVEMENT_SPEED, 0.10); a.put(Attributes.ATTACK_SPEED, 2.0); a.put(Attributes.ATTACK_DAMAGE, 3.0); a.put(Attributes.MAX_HEALTH, -6.0); a.put(Attributes.ARMOR, -8.0); }
            case "lucky_charm" -> { a.put(Attributes.ATTACK_DAMAGE, 4.0); a.put(Attributes.MAX_HEALTH, 8.0); a.put(Attributes.MOVEMENT_SPEED, 0.04); a.put(Attributes.ARMOR, -2.0); }
            case "cheetah" -> { a.put(Attributes.MOVEMENT_SPEED, 0.20); a.put(Attributes.ATTACK_SPEED, 2.0); a.put(Attributes.ATTACK_DAMAGE, -1.0); a.put(Attributes.MAX_HEALTH, -4.0); }
            case "rabbit" -> { a.put(Attributes.MOVEMENT_SPEED, 0.12); a.put(Attributes.MAX_HEALTH, -4.0); a.put(Attributes.ATTACK_DAMAGE, -2.0); a.put(Attributes.KNOCKBACK_RESISTANCE, -0.3); }
            case "miner" -> { a.put(Attributes.ATTACK_DAMAGE, 4.0); a.put(Attributes.ARMOR, 6.0); a.put(Attributes.MAX_HEALTH, 8.0); a.put(Attributes.MOVEMENT_SPEED, -0.04); }
            case "berserker" -> { a.put(Attributes.ATTACK_DAMAGE, 14.0); a.put(Attributes.ATTACK_SPEED, 2.0); a.put(Attributes.MAX_HEALTH, 8.0); a.put(Attributes.ARMOR, -8.0); a.put(Attributes.KNOCKBACK_RESISTANCE, -0.4); }
            case "turtle" -> { a.put(Attributes.MAX_HEALTH, 30.0); a.put(Attributes.ARMOR, 12.0); a.put(Attributes.ARMOR_TOUGHNESS, 10.0); a.put(Attributes.KNOCKBACK_RESISTANCE, 1.0); a.put(Attributes.MOVEMENT_SPEED, -0.075); a.put(Attributes.ATTACK_SPEED, -1.0); }
            case "plant" -> { a.put(Attributes.MAX_HEALTH, 20.0); a.put(Attributes.ARMOR, 8.0); a.put(Attributes.ARMOR_TOUGHNESS, 4.0); a.put(Attributes.MOVEMENT_SPEED, -0.09); a.put(Attributes.ATTACK_DAMAGE, -3.0); }
            case "phoenix" -> { a.put(Attributes.MOVEMENT_SPEED, 0.08); a.put(Attributes.ATTACK_DAMAGE, 6.0); a.put(Attributes.MAX_HEALTH, 12.0); a.put(Attributes.ARMOR, 4.0); }
            case "merchant" -> { a.put(Attributes.MAX_HEALTH, 12.0); a.put(Attributes.ARMOR, 6.0); a.put(Attributes.ATTACK_DAMAGE, -3.0); a.put(Attributes.ATTACK_SPEED, -0.5); }
            case "monk" -> { a.put(Attributes.ATTACK_DAMAGE, 5.0); a.put(Attributes.MOVEMENT_SPEED, 0.07); a.put(Attributes.MAX_HEALTH, 12.0); a.put(Attributes.ARMOR, 4.0); }
            case "sea_lord" -> { a.put(Attributes.ATTACK_DAMAGE, 7.0); a.put(Attributes.MOVEMENT_SPEED, 0.05); a.put(Attributes.MAX_HEALTH, 10.0); a.put(Attributes.ARMOR, 6.0); a.put(Attributes.KNOCKBACK_RESISTANCE, 0.35); }
        }
        return a;
    }

    private static ResourceLocation modifierId(String powerId, Holder<Attribute> attribute) {
        String path = attribute.unwrapKey().map(key -> key.location().getPath()).orElse("attribute");
        return ResourceLocation.fromNamespaceAndPath("random_powers", powerId + "_" + path);
    }

    private static void applyAttributes(ServerPlayer player, Power power) {
        for (Map.Entry<Holder<Attribute>, Double> entry : attributeProfile(power.id()).entrySet()) {
            var instance = player.getAttribute(entry.getKey());
            if (instance == null) continue;
            ResourceLocation id = modifierId(power.id(), entry.getKey());
            instance.removeModifier(id);
            instance.addTransientModifier(new AttributeModifier(id, entry.getValue(), AttributeModifier.Operation.ADD_VALUE));
        }
    }

    private static void removeAttributes(ServerPlayer player, Power power) {
        for (Holder<Attribute> attribute : attributeProfile(power.id()).keySet()) {
            var instance = player.getAttribute(attribute);
            if (instance != null) instance.removeModifier(modifierId(power.id(), attribute));
        }
    }

    private void clearEffects(ServerPlayer player, State state) {
        Power old = powers.get(state.powerId);
        if (old == null) return;
        for (Holder<MobEffect> effect : old.buffs()) player.removeEffect(effect);
        for (Holder<MobEffect> effect : old.debuffs()) player.removeEffect(effect);
        removeAttributes(player, old);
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
        // Every power is intentionally overpowered, but comes with a serious drawback.
        add("Speedster", "Blinding speed and lightning-fast movement.", List.of(MobEffects.SPEED), 5,
                "Your body struggles to keep up: extreme weakness and constant hunger.",
                List.of(MobEffects.WEAKNESS, MobEffects.HUNGER), 2);

        add("Kangaroo", "Massive jumps, slow falling, and high mobility.",
                List.of(MobEffects.JUMP_BOOST, MobEffects.SLOW_FALLING, MobEffects.SPEED), 5,
                "Your legs are exhausted: severe slowness and hunger.",
                List.of(MobEffects.SLOWNESS, MobEffects.HUNGER), 2);

        add("Tank", "Massive health, extreme resistance, and powerful attacks.",
                List.of(MobEffects.HEALTH_BOOST, MobEffects.RESISTANCE, MobEffects.STRENGTH), 3,
                "You're incredibly slow and terrible at mining.",
                List.of(MobEffects.SLOWNESS, MobEffects.MINING_FATIGUE), 2);

        add("Cat Eyes", "Permanent night vision, speed, and enhanced combat senses.",
                List.of(MobEffects.NIGHT_VISION, MobEffects.SPEED, MobEffects.STRENGTH), 2,
                "Bright-light sensitivity leaves you weak and exhausted.",
                List.of(MobEffects.WEAKNESS), 2);

        add("Aquaman", "Breathe underwater, swim extremely fast, and hit harder.",
                List.of(MobEffects.WATER_BREATHING, MobEffects.DOLPHINS_GRACE, MobEffects.CONDUIT_POWER,
                        MobEffects.STRENGTH), 3,
                "On land you become slow, weak, and constantly hungry.",
                List.of(MobEffects.SLOWNESS, MobEffects.WEAKNESS, MobEffects.HUNGER), 2);

        add("Fire Walker", "Complete fire protection, strength, and fast movement.",
                List.of(MobEffects.FIRE_RESISTANCE, MobEffects.STRENGTH, MobEffects.SPEED), 3,
                "Your body burns through energy and you struggle to work.",
                List.of(MobEffects.HUNGER, MobEffects.MINING_FATIGUE), 2);

        add("Hulk", "Incredible strength, haste, resistance, and extra health.",
                List.of(MobEffects.STRENGTH, MobEffects.HASTE, MobEffects.RESISTANCE,
                        MobEffects.HEALTH_BOOST), 3,
                "You are always starving and move painfully slowly.",
                List.of(MobEffects.HUNGER, MobEffects.SLOWNESS), 2);

        add("Wolverine", "Rapid regeneration, extra health, resistance, and strength.",
                List.of(MobEffects.REGENERATION, MobEffects.HEALTH_BOOST, MobEffects.RESISTANCE,
                        MobEffects.STRENGTH), 3,
                "Your healing drains you: weakness, hunger, and mining fatigue.",
                List.of(MobEffects.WEAKNESS, MobEffects.HUNGER, MobEffects.MINING_FATIGUE), 2);

        add("Ghost", "Full invisibility, speed, night vision, and strength.",
                List.of(MobEffects.INVISIBILITY, MobEffects.SPEED, MobEffects.NIGHT_VISION,
                        MobEffects.STRENGTH), 2,
                "You're haunted by darkness and weakness; armor still slips off.",
                List.of(MobEffects.DARKNESS, MobEffects.WEAKNESS), 1);

        add("Lucky Charm", "Extreme luck, strength, speed, and better survival.",
                List.of(MobEffects.LUCK, MobEffects.STRENGTH, MobEffects.SPEED,
                        MobEffects.REGENERATION), 3,
                "Your luck comes at a cost: severe mining fatigue.",
                List.of(MobEffects.MINING_FATIGUE), 2);

        add("Cheetah", "Ridiculous speed with strength and jump boost.",
                List.of(MobEffects.SPEED, MobEffects.STRENGTH, MobEffects.JUMP_BOOST), 5,
                "You burn through food and can barely hit anything accurately.",
                List.of(MobEffects.HUNGER, MobEffects.WEAKNESS), 2);

        add("Rabbit", "Very high speed, huge jumps, and slow falling.",
                List.of(MobEffects.SPEED, MobEffects.JUMP_BOOST, MobEffects.SLOW_FALLING), 4,
                "Your tiny frame is fragile: weakness and low resistance.",
                List.of(MobEffects.WEAKNESS, MobEffects.MINING_FATIGUE), 2);

        add("Miner", "Extreme haste, night vision, strength, and resistance.",
                List.of(MobEffects.HASTE, MobEffects.NIGHT_VISION, MobEffects.STRENGTH,
                        MobEffects.RESISTANCE), 3,
                "Cave life has wrecked your legs and appetite.",
                List.of(MobEffects.SLOWNESS, MobEffects.HUNGER), 2);

        add("Berserker", "Devastating strength, speed, and regeneration.",
                List.of(MobEffects.STRENGTH, MobEffects.SPEED, MobEffects.REGENERATION), 4,
                "Your rage makes you clumsy, starving, and slow to mine.",
                List.of(MobEffects.HUNGER, MobEffects.MINING_FATIGUE), 2);

        add("Turtle", "Huge resistance, extra health, water breathing, and regeneration.",
                List.of(MobEffects.RESISTANCE, MobEffects.HEALTH_BOOST, MobEffects.WATER_BREATHING,
                        MobEffects.REGENERATION), 3,
                "Your shell weighs you down and makes mining difficult.",
                List.of(MobEffects.SLOWNESS, MobEffects.MINING_FATIGUE), 3);

        add("Plant", "Constant regeneration, saturation, resistance, and extra health.",
                List.of(MobEffects.SATURATION, MobEffects.REGENERATION, MobEffects.RESISTANCE,
                        MobEffects.HEALTH_BOOST), 2,
                "You're rooted in place: extreme slowness and weakness.",
                List.of(MobEffects.SLOWNESS, MobEffects.WEAKNESS), 3);

        add("Phoenix", "Fireproof, powerful regeneration, strength, and flight-like mobility.",
                List.of(MobEffects.FIRE_RESISTANCE, MobEffects.REGENERATION, MobEffects.STRENGTH,
                        MobEffects.SLOW_FALLING, MobEffects.SPEED), 3,
                "Your fiery energy leaves you starving and unable to mine properly.",
                List.of(MobEffects.HUNGER, MobEffects.MINING_FATIGUE), 2);

        add("Merchant", "Huge villager discounts, luck, regeneration, and resistance.",
                List.of(MobEffects.HERO_OF_THE_VILLAGE, MobEffects.LUCK, MobEffects.REGENERATION,
                        MobEffects.RESISTANCE), 3,
                "You're unlucky in combat and too distracted to mine.",
                List.of(MobEffects.UNLUCK, MobEffects.MINING_FATIGUE), 2);

        add("Monk", "A powerful all-rounder with strength, speed, regeneration, and resistance.",
                List.of(MobEffects.STRENGTH, MobEffects.SPEED, MobEffects.REGENERATION,
                        MobEffects.RESISTANCE, MobEffects.JUMP_BOOST), 2,
                "Your strict training leaves you hungry, weak, and slow to mine.",
                List.of(MobEffects.HUNGER, MobEffects.WEAKNESS, MobEffects.MINING_FATIGUE), 2);

        add("Sea Lord", "Conduit power, dolphin speed, water breathing, strength, and resistance.",
                List.of(MobEffects.CONDUIT_POWER, MobEffects.DOLPHINS_GRACE, MobEffects.WATER_BREATHING,
                        MobEffects.STRENGTH, MobEffects.RESISTANCE), 3,
                "Away from water you're weak, slow, and constantly hungry.",
                List.of(MobEffects.WEAKNESS, MobEffects.SLOWNESS, MobEffects.HUNGER), 2);
    }
}
