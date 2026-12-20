package com.example.powers;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.datafixers.util.Pair;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.resources.Identifier;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * Server-side only.
 *  - Everyone gets a random power + matching drawback the first time they join.
 *  - Powers are SAVED, so you keep the same power when you rejoin.
 *  - Powers also change your BODY (size, health, jump, reach...) through attributes.
 *  - Each power has real-life style abilities: passives (fire hits, flying, kill heals...)
 *    and an active /ability with a cooldown (Phoenix heals people nearby, etc).
 *  - Operators can /power reroll and /power set.
 *  - Ghosts are fully invisible: they can wear armor, but other players never see it
 *    (see mixin/ClientboundSetEquipmentPacketMixin).
 */
public class RandomPowersMod implements ModInitializer {

    private record Power(
            String id,
            String name,
            String upside,
            List<Holder<MobEffect>> buffs, int buffAmp,
            String downside,
            List<Holder<MobEffect>> debuffs, int debuffAmp) {}

    private record Mod(Identifier id, Holder<Attribute> attribute, double amount, AttributeModifier.Operation op) {}

    private record Body(String text, List<Mod> mods) {}

    @FunctionalInterface
    private interface Action {
        void run(ServerPlayer player, MinecraftServer server);
    }

    private record Ability(String text, int cooldownSeconds, Action action) {}

    private static final AttributeModifier.Operation ADD = AttributeModifier.Operation.ADD_VALUE;
    private static final AttributeModifier.Operation MULT = AttributeModifier.Operation.ADD_MULTIPLIED_BASE;

    private static final class State {
        String powerId;
    }

    private final Random random = new Random();
    private final Map<String, Power> powers = new LinkedHashMap<>();
    private final Map<String, Body> bodies = new HashMap<>();
    private final Map<String, Ability> abilities = new HashMap<>();
    private final Map<UUID, Long> nextUse = new HashMap<>();
    private final Map<UUID, Long> phoenixReady = new HashMap<>();
    private final Map<UUID, State> states = new HashMap<>();
    private Path saveFile;
    private int tickCounter = 0;
    private int ghostCounter = 0;
    private final Set<UUID> armorWarned = new HashSet<>();
    /** Entity ids of players whose armor must be hidden from everyone else. */
    private static volatile Set<Integer> hiddenArmorIds = Set.of();

    // ------------------------------------------------------------------ setup

    @Override
    public void onInitialize() {
        registerPowers();
        registerBodies();
        registerAbilities();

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
            applyBody(player, power);
            passiveTick(player, power);
            announce(player, power, returning);
            refreshHiddenArmor(server);
            server.getPlayerList().broadcastSystemMessage(Component.literal(
                    "\u00a7e" + player.getName().getString() + " \u00a77joined with the power of \u00a76" + power.name()), false);
        });

        // Every second make sure body changes are on; every 5 seconds refresh potion effects
        // (so powers come back after death or milk).
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            tickCounter++;
            if (tickCounter % 20 != 0) return;
            boolean refreshEffects = tickCounter >= 100;
            if (refreshEffects) tickCounter = 0;
            for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
                State state = states.get(p.getUUID());
                if (state == null) continue;
                Power power = powers.get(state.powerId);
                if (power == null) continue;
                applyBody(p, power);
                passiveTick(p, power);
                if (refreshEffects) apply(p, power);
                Long ready = nextUse.get(p.getUUID());
                if (ready != null && System.currentTimeMillis() >= ready) {
                    nextUse.remove(p.getUUID());
                    p.sendSystemMessage(Component.literal("\u00a7aYour ability is ready! \u00a77/ability"));
                }
            }
        });

        // Keep the list of "hidden armor" entities (Ghosts) up to date.
        ServerTickEvents.START_SERVER_TICK.register(this::refreshHiddenArmor);

        // Ghosts can't wear armor: it slips off into their inventory.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ghostCounter < 5) return;
            ghostCounter = 0;
            for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
                if (powerIdOf(p).equals("ghost")) stripArmor(p);
            }
        });

        // Fire Walker: everything you hit catches fire.
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (player instanceof ServerPlayer sp && powerIdOf(sp).equals("fire_walker")) {
                entity.igniteForSeconds(5.0F);
            }
            return InteractionResult.PASS;
        });

        // Wolverine heals on kills, Berserker gets pumped up on kills.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (!(source.getEntity() instanceof ServerPlayer killer) || killer == entity) return;
            String id = powerIdOf(killer);
            if (id.equals("wolverine")) {
                killer.heal(6.0F);
            } else if (id.equals("berserker")) {
                fx(killer, MobEffects.STRENGTH, 10, 2);
                fx(killer, MobEffects.SPEED, 10, 1);
            }
        });

        // Phoenix: a deadly hit revives you in flames, once every 5 minutes.
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (!(entity instanceof ServerPlayer sp) || !powerIdOf(sp).equals("phoenix")) return true;
            long now = System.currentTimeMillis();
            if (now < phoenixReady.getOrDefault(sp.getUUID(), 0L)) return true;
            phoenixReady.put(sp.getUUID(), now + 5 * 60 * 1000L);
            sp.setHealth(sp.getMaxHealth() / 2.0F);
            fx(sp, MobEffects.FIRE_RESISTANCE, 15, 0);
            fx(sp, MobEffects.REGENERATION, 10, 2);
            fx(sp, MobEffects.RESISTANCE, 5, 3);
            for (LivingEntity e : nearby(sp, 6.0)) e.igniteForSeconds(6.0F);
            sp.sendSystemMessage(Component.literal("\u00a76\u00a7lYOU RISE FROM THE ASHES! \u00a7r\u00a77(again in 5 minutes)"));
            return false;
        });

        registerCommands();
    }

    private String powerIdOf(ServerPlayer player) {
        State state = states.get(player.getUUID());
        return state == null ? "" : state.powerId;
    }

    // --------------------------------------------------------------- commands

    private static boolean isOp(CommandSourceStack source) {
        return source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR);
    }

    private void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            // /ability  (anyone): use your power's active ability
            dispatcher.register(Commands.literal("ability").executes(ctx -> useAbility(ctx)));
            dispatcher.register(Commands.literal("power")
                        // /power  (anyone)
                        .executes(ctx -> showOwn(ctx))
                        // /power ability  (anyone)
                        .then(Commands.literal("ability").executes(ctx -> useAbility(ctx)))
                        // /power who  (anyone)
                        .then(Commands.literal("who").executes(ctx -> who(ctx)))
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
                                                        StringArgumentType.getString(ctx, "power")))))));
        });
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

    private int useAbility(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        Power power = powers.get(powerIdOf(p));
        Ability ability = power == null ? null : abilities.get(power.id());
        if (ability == null) {
            ctx.getSource().sendFailure(Component.literal("Your power has no active ability."));
            return 0;
        }
        long now = System.currentTimeMillis();
        long ready = nextUse.getOrDefault(p.getUUID(), 0L);
        if (now < ready) {
            long left = (ready - now + 999) / 1000;
            ctx.getSource().sendFailure(Component.literal("Ability ready in " + left + " seconds."));
            return 0;
        }
        nextUse.put(p.getUUID(), now + ability.cooldownSeconds() * 1000L);
        ability.action().run(p, ctx.getSource().getServer());
        return 1;
    }

    private int who(CommandContext<CommandSourceStack> ctx) {
        StringBuilder sb = new StringBuilder("\u00a76Who has what:");
        for (ServerPlayer p : ctx.getSource().getServer().getPlayerList().getPlayers()) {
            Power power = powers.get(powerIdOf(p));
            sb.append("\n\u00a7e").append(p.getName().getString()).append(" \u00a77- \u00a7f")
              .append(power == null ? "none" : power.name());
        }
        String text = sb.toString();
        ctx.getSource().sendSuccess(() -> Component.literal(text), false);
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
        nextUse.remove(target.getUUID());
        state.powerId = randomPower(state.powerId).id();
        save();
        Power power = powers.get(state.powerId);
        refreshHiddenArmor(ctx.getSource().getServer());
        resyncArmor(ctx.getSource().getServer(), target);
        apply(target, power);
        applyBody(target, power);
        passiveTick(target, power);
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
        nextUse.remove(target.getUUID());
        state.powerId = power.id();
        save();
        refreshHiddenArmor(ctx.getSource().getServer());
        resyncArmor(ctx.getSource().getServer(), target);
        apply(target, power);
        applyBody(target, power);
        passiveTick(target, power);
        announce(target, power, false);
        ctx.getSource().sendSuccess(() -> Component.literal(
                "Set " + target.getName().getString() + " to " + power.name()), true);
        return 1;
    }

    // ------------------------------------------------------------ ghost armor

    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET };

    /** Ghosts can't wear armor: it moves into their inventory (or they get a warning if it's full). */
    private void stripArmor(ServerPlayer player) {
        boolean blocked = false;
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            ItemStack worn = player.getItemBySlot(slot);
            if (worn.isEmpty()) continue;
            if (player.getInventory().add(worn.copy())) {
                player.setItemSlot(slot, ItemStack.EMPTY);
                player.sendSystemMessage(Component.literal("\u00a77Your armor slips off. Ghosts can't wear armor."));
            } else {
                blocked = true;
            }
        }
        if (blocked) {
            if (armorWarned.add(player.getUUID())) {
                player.sendSystemMessage(Component.literal(
                        "\u00a77Your armor can't slip off: your inventory is full! Make room."));
            }
        } else {
            armorWarned.remove(player.getUUID());
        }
    }

    /** Called by the mixin: should this entity's armor be hidden from other players? */
    public static boolean isArmorHidden(int entityId) {
        return hiddenArmorIds.contains(entityId);
    }

    private void refreshHiddenArmor(MinecraftServer server) {
        Set<Integer> ids = new HashSet<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            State state = states.get(p.getUUID());
            if (state != null && "ghost".equals(state.powerId)) ids.add(p.getId());
        }
        hiddenArmorIds = ids;
    }

    /**
     * Re-sends a player's armor to everyone else, so a power change (becoming or
     * leaving Ghost) shows up right away. The mixin hides it if they are a Ghost.
     */
    private static void resyncArmor(MinecraftServer server, ServerPlayer target) {
        List<Pair<EquipmentSlot, ItemStack>> list = new ArrayList<>();
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            list.add(Pair.of(slot, target.getItemBySlot(slot).copy()));
        }
        ClientboundSetEquipmentPacket packet = new ClientboundSetEquipmentPacket(target.getId(), list);
        for (ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other != target) other.connection.send(packet);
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
        Body body = bodies.get(power.id());
        if (body != null) {
            player.sendSystemMessage(Component.literal("\u00a7b~ Body: " + body.text()));
        }
        Ability ability = abilities.get(power.id());
        if (ability != null) {
            player.sendSystemMessage(Component.literal("\u00a7e! /ability (" + ability.cooldownSeconds()
                    + "s cooldown): " + ability.text()));
        }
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
        if (old.id().equals("ghost")) revokeFlight(player);
        for (Holder<MobEffect> effect : old.buffs()) player.removeEffect(effect);
        for (Holder<MobEffect> effect : old.debuffs()) player.removeEffect(effect);
        Body body = bodies.get(old.id());
        if (body == null) return;
        for (Mod mod : body.mods()) {
            AttributeInstance inst = player.getAttribute(mod.attribute());
            if (inst != null) inst.removeModifier(mod.id());
        }
    }

    /** Adds this power's attribute changes (size, health, jump...) if they are not on yet. */
    private void applyBody(ServerPlayer player, Power power) {
        Body body = bodies.get(power.id());
        if (body == null) return;
        for (Mod mod : body.mods()) {
            AttributeInstance inst = player.getAttribute(mod.attribute());
            if (inst == null || inst.getModifier(mod.id()) != null) continue;
            inst.addTransientModifier(new AttributeModifier(mod.id(), mod.amount(), mod.op()));
        }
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

    // -------------------------------------------------------------- passives

    private void passiveTick(ServerPlayer player, Power power) {
        switch (power.id()) {
            case "ghost" -> {
                grantFlight(player);
                stripArmor(player);
            }
            case "aquaman" -> {
                if (player.isInWater()) {
                    fx(player, MobEffects.STRENGTH, 4, 1);
                    fx(player, MobEffects.REGENERATION, 4, 1);
                }
            }
            case "berserker" -> {
                // Last Stand: at 3 hearts or less, you go into a rage.
                if (player.getHealth() <= 6.0F) {
                    fx(player, MobEffects.STRENGTH, 4, 2);
                    fx(player, MobEffects.SPEED, 4, 1);
                }
            }
            case "plant" -> {
                if (player.level().isRaining()) fx(player, MobEffects.REGENERATION, 4, 0);
            }
            case "monk" -> {
                // Meditate: sneak to heal and harden.
                if (player.isShiftKeyDown()) {
                    fx(player, MobEffects.REGENERATION, 4, 1);
                    fx(player, MobEffects.RESISTANCE, 4, 0);
                }
            }
            case "miner" -> {
                if (player.getY() < 50.0) fx(player, MobEffects.HASTE, 4, 4);
            }
            default -> { }
        }
    }

    private static void grantFlight(ServerPlayer player) {
        if (player.isCreative() || player.isSpectator()) return;
        if (!player.getAbilities().mayfly) {
            player.getAbilities().mayfly = true;
            player.onUpdateAbilities();
        }
    }

    private static void revokeFlight(ServerPlayer player) {
        if (player.isCreative() || player.isSpectator()) return;
        player.getAbilities().mayfly = false;
        player.getAbilities().flying = false;
        player.onUpdateAbilities();
    }

    // -------------------------------------------------------------- abilities

    private static void fx(LivingEntity entity, Holder<MobEffect> effect, int seconds, int amplifier) {
        entity.addEffect(new MobEffectInstance(effect, seconds * 20, amplifier));
    }

    private static List<LivingEntity> nearby(ServerPlayer player, double radius) {
        List<LivingEntity> result = new ArrayList<>();
        for (LivingEntity e : player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(radius))) {
            if (e != player) result.add(e);
        }
        return result;
    }

    private static void giveItem(ServerPlayer player, ItemStack stack) {
        if (!player.getInventory().add(stack)) {
            player.sendSystemMessage(Component.literal("\u00a77Your inventory is full, the item was lost."));
        }
    }

    private void ability(String powerId, String text, int cooldownSeconds, Action action) {
        abilities.put(powerId, new Ability(text, cooldownSeconds, action));
    }

    private void registerAbilities() {
        ability("speedster", "Overdrive: Speed V and Haste III for 10 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.SPEED, 10, 4);
            fx(p, MobEffects.HASTE, 10, 2);
        });

        ability("kangaroo", "Mega Jump: giant jumps for 6 seconds, then you float down softly.", 30, (p, server) -> {
            fx(p, MobEffects.JUMP_BOOST, 6, 7);
            fx(p, MobEffects.SLOW_FALLING, 12, 0);
        });

        ability("tank", "Brace: huge absorption and damage resistance for 8 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.ABSORPTION, 8, 4);
            fx(p, MobEffects.RESISTANCE, 8, 2);
        });

        ability("cat_eyes", "Prowl: Speed III, Jump Boost III and Strength II for 6 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.SPEED, 6, 2);
            fx(p, MobEffects.JUMP_BOOST, 6, 2);
            fx(p, MobEffects.STRENGTH, 6, 1);
        });

        ability("aquaman", "Tidal Surge: Dolphin's Grace, Conduit Power and Regeneration for 15 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.DOLPHINS_GRACE, 15, 2);
            fx(p, MobEffects.CONDUIT_POWER, 15, 0);
            fx(p, MobEffects.REGENERATION, 15, 1);
        });

        ability("fire_walker", "Flame Burst: sets everything within 6 blocks on fire.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 6.0)) e.igniteForSeconds(6.0F);
        });

        ability("hulk", "Hulk Out: Strength III, Resistance II and Jump Boost III for 10 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.STRENGTH, 10, 2);
            fx(p, MobEffects.RESISTANCE, 10, 1);
            fx(p, MobEffects.JUMP_BOOST, 10, 2);
        });

        ability("wolverine", "Healing Factor: Regeneration V and Resistance for 8 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.REGENERATION, 8, 4);
            fx(p, MobEffects.RESISTANCE, 8, 0);
        });

        ability("ghost", "Haunting: everything within 8 blocks gets Nausea, Weakness II and Slowness II for 6 seconds, and you get Speed IV.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.NAUSEA, 6, 0);
                fx(e, MobEffects.WEAKNESS, 6, 1);
                fx(e, MobEffects.SLOWNESS, 6, 1);
            }
            fx(p, MobEffects.SPEED, 6, 3);
        });

        ability("lucky_charm", "Jackpot: get a random loot item.", 60, (p, server) -> {
            ItemStack[] loot = {
                    new ItemStack(Items.DIAMOND, 1), new ItemStack(Items.EMERALD, 3),
                    new ItemStack(Items.GOLDEN_APPLE, 1), new ItemStack(Items.GOLD_INGOT, 4),
                    new ItemStack(Items.IRON_INGOT, 6), new ItemStack(Items.COOKED_BEEF, 8),
                    new ItemStack(Items.EXPERIENCE_BOTTLE, 5) };
            giveItem(p, loot[random.nextInt(loot.length)]);
        });

        ability("cheetah", "Burst: Speed VI for 5 seconds.", 30, (p, server) ->
                fx(p, MobEffects.SPEED, 5, 5));

        ability("rabbit", "Hop Hop: Jump Boost V, Speed II and Slow Falling for 10 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.JUMP_BOOST, 10, 4);
            fx(p, MobEffects.SPEED, 10, 1);
            fx(p, MobEffects.SLOW_FALLING, 10, 0);
        });

        ability("miner", "Dig Frenzy: Haste V and Night Vision for 15 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.HASTE, 15, 4);
            fx(p, MobEffects.NIGHT_VISION, 15, 0);
        });

        ability("berserker", "Rage: Strength IV and Speed II for 8 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.STRENGTH, 8, 3);
            fx(p, MobEffects.SPEED, 8, 1);
        });

        ability("turtle", "Shell: Resistance IV and Slowness V for 8 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.RESISTANCE, 8, 3);
            fx(p, MobEffects.SLOWNESS, 8, 4);
        });

        ability("plant", "Bloom: Regeneration IV and Saturation for 10 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.REGENERATION, 10, 3);
            fx(p, MobEffects.SATURATION, 10, 0);
        });

        ability("phoenix", "Rebirth: heals you and every player within 12 blocks by 6 hearts.", 30, (p, server) -> {
            for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                if (other.level() != p.level() || other.distanceToSqr(p) > 12.0 * 12.0) continue;
                other.heal(12.0F);
                if (other != p) {
                    other.sendSystemMessage(Component.literal(
                            "\u00a76" + p.getName().getString() + " \u00a7ehealed you with Rebirth!"));
                }
            }
            p.sendSystemMessage(Component.literal("\u00a76Rebirth! \u00a7eEveryone nearby was healed."));
        });

        ability("merchant", "Pay Day: get 1 to 3 emeralds.", 90, (p, server) ->
                giveItem(p, new ItemStack(Items.EMERALD, 1 + random.nextInt(3))));

        ability("monk", "Inner Peace: heals you by 4 hearts and gives Regeneration II for 10 seconds.", 30, (p, server) -> {
            p.heal(8.0F);
            fx(p, MobEffects.REGENERATION, 10, 1);
        });

        ability("sea_lord", "Deep Dive: Conduit Power, Dolphin's Grace, Water Breathing and Night Vision for 20 seconds.", 30, (p, server) -> {
            fx(p, MobEffects.CONDUIT_POWER, 20, 0);
            fx(p, MobEffects.DOLPHINS_GRACE, 20, 1);
            fx(p, MobEffects.WATER_BREATHING, 20, 0);
            fx(p, MobEffects.NIGHT_VISION, 20, 0);
        });
    }

    // ---------------------------------------------------------------- bodies

    private static Mod mod(String key, Holder<Attribute> attribute, AttributeModifier.Operation op, double amount) {
        return new Mod(Identifier.fromNamespaceAndPath("random_powers", "power_" + key), attribute, amount, op);
    }

    private void body(String powerId, String text, Mod... mods) {
        bodies.put(powerId, new Body(text, List.of(mods)));
    }

    private void registerBodies() {
        body("speedster", "Slim and light on your feet.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.25), mod("scale", Attributes.SCALE, MULT, -0.1));
        body("kangaroo", "Strong legs: super jumps and no fall damage from short drops.",
                mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.5), mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 5));
        body("tank", "Huge, heavy and hard to push around.",
                mod("scale", Attributes.SCALE, MULT, 0.3), mod("health", Attributes.MAX_HEALTH, ADD, 10),
                mod("armor", Attributes.ARMOR, ADD, 4), mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.5));
        body("cat_eyes", "Small and quick like a cat, and you always land on your feet.",
                mod("scale", Attributes.SCALE, MULT, -0.25), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1),
                mod("step", Attributes.STEP_HEIGHT, ADD, 0.4), mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 20));
        body("aquaman", "Built for the water.",
                mod("water", Attributes.WATER_MOVEMENT_EFFICIENCY, ADD, 0.6), mod("oxygen", Attributes.OXYGEN_BONUS, ADD, 5));
        body("fire_walker", "Burning hot fists.",
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2));
        body("hulk", "Giant, strong and long-armed.",
                mod("scale", Attributes.SCALE, MULT, 0.5), mod("health", Attributes.MAX_HEALTH, ADD, 6),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 3), mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.3),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1));
        body("wolverine", "Claws: you hit faster and harder.",
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2), mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1.5));
        body("ghost", "Light as air and a bit quicker.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15));
        body("lucky_charm", "Pure luck.",
                mod("luck", Attributes.LUCK, ADD, 3));
        body("cheetah", "Lean sprinter.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.4), mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.2));
        body("rabbit", "Tiny and springy.",
                mod("scale", Attributes.SCALE, MULT, -0.35), mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.4),
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15), mod("step", Attributes.STEP_HEIGHT, ADD, 0.4));
        body("miner", "Short and stocky: you break blocks faster.",
                mod("scale", Attributes.SCALE, MULT, -0.15), mod("break_speed", Attributes.BLOCK_BREAK_SPEED, ADD, 1.0));
        body("berserker", "Bigger and angrier.",
                mod("scale", Attributes.SCALE, MULT, 0.15), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 4),
                mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1));
        body("turtle", "Hard shell: low, tough and hard to knock back.",
                mod("scale", Attributes.SCALE, MULT, -0.2), mod("armor", Attributes.ARMOR, ADD, 6),
                mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.6), mod("health", Attributes.MAX_HEALTH, ADD, 4));
        body("plant", "Tall and sturdy.",
                mod("scale", Attributes.SCALE, MULT, 0.2), mod("health", Attributes.MAX_HEALTH, ADD, 4));
        body("phoenix", "Light wings: floaty jumps and soft landings.",
                mod("gravity", Attributes.GRAVITY, MULT, -0.25), mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.3),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 10));
        body("merchant", "Long reach for grabbing deals.",
                mod("block_reach", Attributes.BLOCK_INTERACTION_RANGE, ADD, 2),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1));
        body("monk", "Fit and focused.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1),
                mod("health", Attributes.MAX_HEALTH, ADD, 2));
        body("sea_lord", "Lord of the deep.",
                mod("water", Attributes.WATER_MOVEMENT_EFFICIENCY, ADD, 1.0), mod("oxygen", Attributes.OXYGEN_BONUS, ADD, 10));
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

        add("Aquaman", "Breathe underwater and swim like a dolphin. In water you get stronger and heal.", List.of(MobEffects.WATER_BREATHING, MobEffects.DOLPHINS_GRACE), 0,
                "Dry land makes you weak.", List.of(MobEffects.WEAKNESS), 1);

        add("Fire Walker", "Fire and lava can't hurt you, and everything you hit catches fire.", List.of(MobEffects.FIRE_RESISTANCE), 0,
                "Being this hot burns calories.", List.of(MobEffects.HUNGER), 0);

        add("Hulk", "Hit hard and mine fast.", List.of(MobEffects.STRENGTH, MobEffects.HASTE), 1,
                "HULK HUNGRY. HULK ALWAYS HUNGRY.", List.of(MobEffects.HUNGER), 2);

        add("Wolverine", "You heal constantly, and every kill heals you more.", List.of(MobEffects.REGENERATION), 1,
                "Healing takes all your strength.", List.of(MobEffects.WEAKNESS), 1);

        add("Ghost", "Nobody can see you, and you can FLY (only Ghost can).", List.of(MobEffects.INVISIBILITY), 0,
                "Your eyes are hollow: you're half blind and can't sprint. Ghosts also can't wear armor.", List.of(MobEffects.BLINDNESS), 0);

        add("Lucky Charm", "Better loot luck.", List.of(MobEffects.LUCK), 2,
                "Luck has no time for hard work.", List.of(MobEffects.MINING_FATIGUE), 0);

        // ---- new powers ----
        add("Cheetah", "Absurdly fast.", List.of(MobEffects.SPEED), 3,
                "Sprinting burns through your food.", List.of(MobEffects.HUNGER), 1);

        add("Rabbit", "Quick and bouncy.", List.of(MobEffects.SPEED, MobEffects.JUMP_BOOST), 1,
                "Tiny paws, tiny punches.", List.of(MobEffects.WEAKNESS), 0);

        add("Miner", "Dig like crazy and see in the dark. Underground you dig at Haste V.", List.of(MobEffects.HASTE, MobEffects.NIGHT_VISION), 2,
                "Short legs from all those caves.", List.of(MobEffects.SLOWNESS), 0);

        add("Berserker", "Hit like a truck. Every kill pumps you up, and at low health you go into a Last Stand rage.", List.of(MobEffects.STRENGTH), 2,
                "Rage blurs your vision.", List.of(MobEffects.NAUSEA), 0);

        add("Turtle", "Very tough and you can breathe underwater.", List.of(MobEffects.RESISTANCE, MobEffects.WATER_BREATHING), 2,
                "Very, very slow.", List.of(MobEffects.SLOWNESS), 2);

        add("Plant", "Never hungry, slowly heal, and rain makes you regenerate.", List.of(MobEffects.SATURATION, MobEffects.REGENERATION), 0,
                "Frail and floppy.", List.of(MobEffects.WEAKNESS), 1);

        add("Phoenix", "Fireproof, you heal, and you rise from the ashes: a deadly hit revives you in flames (once every 5 minutes).", List.of(MobEffects.FIRE_RESISTANCE, MobEffects.REGENERATION), 0,
                "Wings are bad at digging.", List.of(MobEffects.MINING_FATIGUE), 0);

        add("Merchant", "Villagers give you huge discounts.", List.of(MobEffects.HERO_OF_THE_VILLAGE), 4,
                "Terrible luck with everything else.", List.of(MobEffects.UNLUCK), 2);

        add("Monk", "Balanced: a bit stronger, faster and healthier. Sneak to meditate and heal.", List.of(MobEffects.STRENGTH, MobEffects.SPEED, MobEffects.REGENERATION), 0,
                "Fasting makes you hungry.", List.of(MobEffects.HUNGER), 0);

        add("Sea Lord", "Conduit power and dolphin speed in water.", List.of(MobEffects.CONDUIT_POWER, MobEffects.DOLPHINS_GRACE), 0,
                "Landlubbers are weak.", List.of(MobEffects.WEAKNESS), 0);
    }
}
