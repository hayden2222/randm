package com.example.powers;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntConsumer;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.datafixers.util.Pair;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.resources.Identifier;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * Server-side only.
 *  - Everyone gets a random power + matching drawback the first time they join.
 *  - Powers are SAVED, so you keep the same power when you rejoin.
 *  - Powers also change your BODY (size, health, jump, reach...) through attributes.
 *  - Each power has real-life style abilities: passives (fire hits, flying, kill heals...)
 *    and an active /ability with a cooldown (Phoenix heals people nearby, etc).
 *  - /power ui opens your character screen: toggle passives, particles and sounds, pick an unlockable
 *    particle trail, and use your ability or ultimate with one click.
 *  - Operators can /power reroll and /power set.
 *  - Every power has its own particles, sounds and animations (see "particles, sounds & animations").
 *  - Ghosts are fully invisible: they can't wear armor (it slips into their inventory)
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

    private record Ultimate(String text, int cooldownSeconds, Action action) {}

    /** Timelord: where you were (and how healthy) at one moment in time. */
    private record Snapshot(ServerLevel level, double x, double y, double z, float health) {}

    private static final AttributeModifier.Operation ADD = AttributeModifier.Operation.ADD_VALUE;
    private static final AttributeModifier.Operation MULT = AttributeModifier.Operation.ADD_MULTIPLIED_BASE;

    private static final class State {
        String powerId;
        int level = 1;
        int xp = 0;
    }

    private final Random random = new Random();
    private final Map<String, Power> powers = new LinkedHashMap<>();
    private final Map<String, Body> bodies = new HashMap<>();
    private final Map<String, Ability> abilities = new HashMap<>();
    private final Map<String, String> passives = new HashMap<>();
    private final Map<String, Ultimate> ultimates = new HashMap<>();
    private final Map<UUID, Long> ultNextUse = new HashMap<>();
    private final List<Holder<MobEffect>> goodEffects = List.of(
            MobEffects.SPEED, MobEffects.STRENGTH, MobEffects.JUMP_BOOST, MobEffects.RESISTANCE,
            MobEffects.REGENERATION, MobEffects.HASTE, MobEffects.FIRE_RESISTANCE, MobEffects.NIGHT_VISION);
    private final Map<UUID, Long> nextUse = new HashMap<>();
    private final Map<UUID, Long> phoenixReady = new HashMap<>();
    private final Map<UUID, Long> timelordReady = new HashMap<>();
    private final Map<UUID, Deque<Snapshot>> history = new HashMap<>();
    /** Gojo: players hit by Blue (uuid -> mark expires at). A death while marked means a Nether respawn. */
    private final Map<UUID, Long> blueMarks = new HashMap<>();
    private final Set<UUID> pendingNether = new HashSet<>();
    /** Join popup: uuid -> {seconds left before showing, 1 if returning}. */
    private final Map<UUID, int[]> pendingTitle = new HashMap<>();
    private final Map<UUID, Long> redNextUse = new HashMap<>();
    /** Yandere: who each Yandere is obsessed with (yandere uuid -> darling uuid). */
    private final Map<UUID, UUID> darlings = new HashMap<>();
    private final Map<UUID, Long> tetherNextUse = new HashMap<>();
    /** Power levels: total xp needed for levels 1..5. Only killing players gives xp (5 per kill); mobs give none. */
    private static final int[] LEVEL_XP = {0, 10, 30, 60, 100};
    private boolean dirty = false;
    private final Set<UUID> pendingEnd = new HashSet<>();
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
        registerUltimates();
        registerPassiveTexts();
        registerNewPowers();
        registerGojo();
        registerYandere();
        registerRarePowers();
        registerEpicPowers();
        registerEngineer();
        registerFunPowers();
        registerEffects();

        loadSettings();
        loadPlayerData();
        registerStats();

        saveFile = FabricLoader.getInstance().getConfigDir().resolve("random_powers.properties");
        load();

        // Write any unsaved xp and levels before the server closes.
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            save();
            savePlayerData();
        });

        // Respawn with your body and level already applied, and every heart filled.
        net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, player, alive) -> {
            State state = states.get(player.getUUID());
            Power power = state == null ? null : powers.get(state.powerId);
            if (power == null) return;
            apply(player, power);
            applyBody(player, power);
            applyLevel(player, state);
            if (!alive) player.setHealth(player.getMaxHealth());
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            UUID gone = handler.getPlayer().getUUID();
            pendingTitle.remove(gone);
            history.remove(gone); // no rewinding to before you logged out
            mandomPast.remove(gone);
        });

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
            pendingTitle.put(player.getUUID(), new int[] {3, returning ? 1 : 0});
            if (!returning) onNewPower(player, power, server);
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
            if (dirty) {
                dirty = false;
                save();
            }
            if (playersDirty) {
                playersDirty = false;
                savePlayerData();
            }
            for (ServerPlayer p : new ArrayList<>(server.getPlayerList().getPlayers())) {
                showTimers(p);
                if (p.isAlive() && pendingEnd.remove(p.getUUID())) sendToOuterEnd(p, server);
                if (p.isAlive() && pendingNether.remove(p.getUUID())) sendToNether(p, server);
                int[] titleWait = pendingTitle.get(p.getUUID());
                if (titleWait != null && p.isAlive() && --titleWait[0] <= 0) {
                    pendingTitle.remove(p.getUUID());
                    Power shown = powers.get(powerIdOf(p));
                    if (shown != null) showTitle(p, shown, titleWait[1] == 1);
                }
                State state = states.get(p.getUUID());
                if (state == null) continue;
                Power power = powers.get(state.powerId);
                if (power == null) continue;
                applyBody(p, power);
                applyLevel(p, state);
                passiveTick(p, power);
                if (power.id().equals("timelord")) recordHistory(p);
                if (refreshEffects) {
                    apply(p, power);
                    applyLevelBoost(p, power, state);
                }
                Long ready = nextUse.get(p.getUUID());
                if (ready != null && System.currentTimeMillis() >= ready) {
                    nextUse.remove(p.getUUID());
                    p.sendSystemMessage(Component.literal("\u00a7aYour ability is ready! \u00a77/ability"));
                    readyFx(p, false);
                }
                Long redReady = redNextUse.get(p.getUUID());
                if (redReady != null && System.currentTimeMillis() >= redReady) {
                    redNextUse.remove(p.getUUID());
                    p.sendSystemMessage(Component.literal("\u00a7c\u00a7lRed \u00a7r\u00a7ais ready! \u00a77/ability red"));
                    readyFx(p, false);
                }
                Long ultReady = ultNextUse.get(p.getUUID());
                if (ultReady != null && System.currentTimeMillis() >= ultReady) {
                    ultNextUse.remove(p.getUUID());
                    p.sendSystemMessage(Component.literal("\u00a7c\u00a7lYour ULTIMATE is ready! \u00a7r\u00a77/ultimate"));
                    readyFx(p, true);
                }
            }
        });

        // Reroll Power core: right-click it to reroll your power.
        UseItemCallback.EVENT.register((player, world, hand) -> useSpecialItem(player, hand));
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> useSpecialItem(player, hand));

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

        net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, be) ->
                !(player instanceof ServerPlayer sp && heldByTimeStop(sp)));
        // Stops people taking the gear off the cutscene's armor stands.
        net.fabricmc.fabric.api.event.player.UseEntityCallback.EVENT.register((player, level, hand, entity, hit) ->
                cutscenes.values().stream().anyMatch(c -> c.ghost == entity || c.camera == entity)
                        ? InteractionResult.FAIL : InteractionResult.PASS);

        // The cutscene's armor stands can't be damaged, so their gear never drops.
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) ->
                cutscenes.values().stream().noneMatch(c -> c.ghost == entity || c.camera == entity));

        // Extra effects for Merchant and Turtle, refreshed every second.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % 20 != 0) return;
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (powerIdOf(p).equals("merchant")) {
                    fx(p, MobEffects.SPEED, 3, 1);
                    fx(p, MobEffects.RESISTANCE, 3, 0);
                } else if (powerIdOf(p).equals("turtle")) {
                    fx(p, MobEffects.STRENGTH, 3, 1);
                }
            }
        });

        // Timelord: remember the last 6 seconds of all players and nearby creatures for Mandom.
        ServerTickEvents.END_SERVER_TICK.register(this::recordMandom);

        // /power ui: live timers.
        ServerTickEvents.END_SERVER_TICK.register(this::refreshOpenUis);

        // Dragon: growing up and flying.
        ServerTickEvents.END_SERVER_TICK.register(this::tickDragons);

        // Speedster: time stop and time travel.
        ServerTickEvents.END_SERVER_TICK.register(this::tickSpeedsters);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(this::endTimeStop);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            cutscenes.values().forEach(c -> { c.ghost.discard(); c.camera.discard(); });
            cutscenes.clear();
        });

        // Speedster runs across water.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            clearWaterSteps(false);
            if (!WORLD_EFFECTS) return;
            for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                if (!sp.isAlive() || sp.isSpectator() || sp.isShiftKeyDown()) continue;
                if (!powerIdOf(sp).equals("speedster") || passivesOff.contains(sp.getUUID())) continue;
                ServerLevel level = (ServerLevel) sp.level();
                // Sprint to get onto water; once you're on it you can also walk or stand.
                Map<BlockPos, Integer> mine = waterSteps.get(level);
                boolean onWater = mine != null && mine.containsKey(BlockPos.containing(sp.getX(), sp.getY() - 0.5, sp.getZ()));
                if (sp.isSprinting() || onWater) waterRun(level, sp);
            }
        });
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(server -> clearWaterSteps(true));

        // /power ui: run queued clicks, and draw cosmetic trails.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (!uiLater.isEmpty()) {
                List<Runnable> run = new ArrayList<>(uiLater);
                uiLater.clear();
                for (Runnable r : run) r.run();
            }
            if (trails.isEmpty() || server.getTickCount() % 4 != 0) return;
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                String trail = trails.get(p.getUUID());
                ParticleOptions type = trail == null ? null : trailParticle(trail);
                if (type == null || !p.isAlive() || p.isSpectator() || p.isInvisible()) continue;
                State st = states.get(p.getUUID());
                if ((st == null ? 1 : st.level) < trailLevel(trail)) continue;
                ((ServerLevel) p.level()).sendParticles(type, p.getX(), p.getY() + 0.15, p.getZ(), 2, 0.25, 0.05, 0.25, 0.0);
            }
        });

        // On-hit passives.
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!(player instanceof ServerPlayer sp)) return InteractionResult.PASS;
            if (heldByTimeStop(sp)) return InteractionResult.FAIL;
            // Passives need a charged hit, so spam-clicking can't trigger them over and over.
            if (sp.isSpectator() || !(entity instanceof LivingEntity living) || !living.isAlive()
                    || sp.getAttackStrengthScale(0.5F) < 0.9F) return InteractionResult.PASS;
            String id = powerIdOf(sp);
            hitFx(sp, entity, id);
            if (passivesOff.contains(sp.getUUID())) return InteractionResult.PASS;
            if (id.equals("fire_walker") || id.equals("dragon")) {
                entity.igniteForSeconds(5.0F);
            } else if (entity instanceof LivingEntity target) {
                switch (id) {
                    case "cat_eyes" -> fx(target, MobEffects.SLOWNESS, 3, 0);
                    case "speedster" -> {
                        // Velocity Strike: a hit at full sprint lands like a truck.
                        if (sp.isSprinting()) {
                            target.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 0));
                            fx(target, MobEffects.SLOWNESS, 2, 1);
                        }
                    }
                    case "spider" -> fx(target, MobEffects.POISON, 4, 0);
                    case "zombie" -> fx(target, MobEffects.HUNGER, 6, 1);
                    case "wizard" -> fx(target, MobEffects.GLOWING, 6, 0);
                    case "ninja" -> fx(sp, MobEffects.SPEED, 3, 1);
                    case "frost" -> {
                        fx(target, MobEffects.SLOWNESS, 3, 2);
                        fx(target, MobEffects.MINING_FATIGUE, 3, 0);
                    }
                    case "necromancer" -> fx(target, MobEffects.WITHER, 3, 0);
                    case "samurai" -> {
                        fx(sp, MobEffects.STRENGTH, 4, 1);
                        fx(sp, MobEffects.SPEED, 4, 1);
                    }
                    case "shadow" -> fx(target, MobEffects.BLINDNESS, 2, 0);
                    case "sandman" -> fx(target, MobEffects.BLINDNESS, 2, 0);
                    case "gravity" -> fx(target, MobEffects.LEVITATION, 1, 0);
                    case "sukuna" -> {
                        fx(target, MobEffects.WITHER, 3, 0);
                        fx(target, MobEffects.SLOWNESS, 2, 0);
                        if (random.nextInt(4) == 0) dismantle(sp, 4.0, 0);
                    }
                    case "saitama" -> {
                        ServerLevel sl = (ServerLevel) sp.level();
                        boolean serious = random.nextInt(5) == 0;
                        pushAway(sl, target, sp, serious ? 12.0 : 2.0);
                        if (serious) {
                            target.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 2));
                            fx(target, MobEffects.SLOWNESS, 3, 2);
                            burst(sl, ParticleTypes.EXPLOSION, target.getX(), target.getY() + 1.0, target.getZ(), 3, 0.5, 0.0);
                            sound(sl, target.getX(), target.getY(), target.getZ(), SoundEvents.WARDEN_SONIC_BOOM, 1.0F, 1.4F);
                        }
                    }
                    case "hunter" -> fx(sp, MobEffects.SPEED, 3, 1);
                    case "timelord" -> {
                        fx(target, MobEffects.SLOWNESS, 4, 1);
                        fx(target, MobEffects.WEAKNESS, 4, 0);
                    }
                    default -> { }
                }
            }
            return InteractionResult.PASS;
        });

        // When-hurt passives.
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            // Yandere jealousy: whoever hurts a Darling gets marked.
            if (entity instanceof ServerPlayer darling && source.getEntity() instanceof LivingEntity attacker
                    && attacker != darling) {
                for (Map.Entry<UUID, UUID> pair : darlings.entrySet()) {
                    if (pair.getValue().equals(darling.getUUID()) && !pair.getKey().equals(attacker.getUUID())) {
                        fx(attacker, MobEffects.WEAKNESS, 10, 0);
                        fx(attacker, MobEffects.SLOWNESS, 6, 1);
                        fx(attacker, MobEffects.GLOWING, 10, 0);
                    }
                }
            }
            if (!(entity instanceof ServerPlayer sp)) return true;
            if (passivesOff.contains(sp.getUUID())) return true;
            if (powerIdOf(sp).equals("gojo") && source.getDirectEntity() != null) {
                // Infinity: arrows never land. (Matched by entity id so it works across versions.)
                String hitBy = source.getDirectEntity().getType().toString();
                if (hitBy.endsWith(".arrow") || hitBy.endsWith(".spectral_arrow")) {
                    infinityFx(sp);
                    return false;
                }
            }
            switch (powerIdOf(sp)) {
                case "hulk" -> {
                    fx(sp, MobEffects.STRENGTH, 6, 2);
                    hurtFx(sp);
                }
                case "turtle" -> {
                    fx(sp, MobEffects.RESISTANCE, 3, 1);
                    hurtFx(sp);
                }
                case "rabbit" -> {
                    fx(sp, MobEffects.SPEED, 5, 2);
                    hurtFx(sp);
                }
                case "enderman" -> {
                    if (random.nextInt(5) == 0) {
                        ServerLevel blinkFrom = (ServerLevel) sp.level();
                        Vec3 blinkStart = sp.position();
                        blink(sp);
                        teleportFx(blinkFrom, blinkStart, sp, "enderman");
                    }
                }
                case "stormcaller" -> {
                    if (random.nextInt(4) == 0) {
                        stormFx(sp);
                        for (LivingEntity e : nearby(sp, 4.0)) {
                            fx(e, MobEffects.SLOWNESS, 3, 2);
                            fx(e, MobEffects.WEAKNESS, 3, 1);
                        }
                    }
                }
                case "timelord" -> {
                    fx(sp, MobEffects.SPEED, 3, 3);
                    hurtFx(sp);
                }
                case "bee" -> {
                    // Sting Back: whoever hurts you is poisoned.
                    if (source.getEntity() instanceof LivingEntity stinger && stinger != sp) {
                        fx(stinger, MobEffects.POISON, 4, 0);
                        hurtFx(sp);
                    }
                }
                case "creeper" -> {
                    // Hiss: sometimes whoever hits you gets blasted back (no block damage).
                    if (random.nextInt(4) == 0 && source.getEntity() instanceof LivingEntity puncher && puncher != sp) {
                        ServerLevel sl = (ServerLevel) sp.level();
                        pushAway(sl, puncher, sp, 4.0);
                        burst(sl, ParticleTypes.EXPLOSION, sp.getX(), sp.getY() + 1.0, sp.getZ(), 2, 0.3, 0.0);
                        sound(sl, sp.getX(), sp.getY(), sp.getZ(), SoundEvents.CREEPER_PRIMED, 0.8F, 1.2F);
                    }
                }
                case "tsundere" -> {
                    // Tsun-tsun: whoever hits you gets told off.
                    if (source.getEntity() instanceof LivingEntity puncher && puncher != sp) {
                        fx(puncher, MobEffects.WEAKNESS, 3, 1);
                        fx(puncher, MobEffects.SLOWNESS, 3, 0);
                        hurtFx(sp);
                    }
                }
                default -> { }
            }
            return true;
        });

        // Wolverine heals on kills, Berserker gets pumped up on kills.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer victim) loseLevel(victim);
            if (!(source.getEntity() instanceof ServerPlayer killer) || killer == entity) return;
            if (entity instanceof ServerPlayer) gainXp(killer, 5);
            String id = powerIdOf(killer);
            killFx(killer, entity, id);
            if (passivesOff.contains(killer.getUUID())) return;
            if (id.equals("wolverine")) {
                killer.heal(6.0F);
            } else if (id.equals("vampire")) {
                killer.heal(8.0F);
            } else if (id.equals("lucky_charm") && random.nextInt(100) < 15) {
                giveItem(killer, randomLoot());
            } else if (id.equals("merchant") && random.nextInt(100) < 25) {
                giveItem(killer, new ItemStack(Items.EMERALD, 1));
            } else if (id.equals("berserker")) {
                fx(killer, MobEffects.STRENGTH, 10, 2);
                fx(killer, MobEffects.SPEED, 10, 1);
            } else if (id.equals("necromancer")) {
                killer.heal(4.0F);
                fx(killer, MobEffects.ABSORPTION, 15, 1);
            } else if (id.equals("gambler") && random.nextInt(100) < 20) {
                giveItem(killer, randomLoot());
            } else if (id.equals("hunter")) {
                killer.heal(4.0F);
            } else if (id.equals("sukuna")) {
                killer.heal(6.0F);
                fx(killer, MobEffects.STRENGTH, 5, 2);
            } else if (id.equals("saitama")) {
                killer.heal(4.0F);
            } else if (id.equals("chef") && random.nextInt(100) < 30) {
                giveItem(killer, new ItemStack(Items.COOKED_BEEF, 2));
            }
        });

        // Phoenix: a deadly hit revives you in flames, once every 5 minutes.
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (!(entity instanceof ServerPlayer sp) || !powerIdOf(sp).equals("phoenix") || passivesOff.contains(sp.getUUID())) return true;
            if (source.is(net.minecraft.tags.DamageTypeTags.BYPASSES_INVULNERABILITY)) return true; // /kill and the void still work
            long now = System.currentTimeMillis();
            if (now < phoenixReady.getOrDefault(sp.getUUID(), 0L)) return true;
            phoenixReady.put(sp.getUUID(), now + 5 * 60 * 1000L);
            sp.setHealth(sp.getMaxHealth() / 2.0F);
            fx(sp, MobEffects.FIRE_RESISTANCE, 15, 0);
            fx(sp, MobEffects.REGENERATION, 10, 2);
            fx(sp, MobEffects.RESISTANCE, 5, 3);
            for (LivingEntity e : nearby(sp, 6.0)) e.igniteForSeconds(6.0F);
            phoenixFx(sp);
            sp.sendSystemMessage(Component.literal("\u00a76\u00a7lYOU RISE FROM THE ASHES! \u00a7r\u00a77(again in 5 minutes)"));
            return false;
        });

        // Timelord: a deadly hit rewinds time 10 seconds, once every 4 minutes.
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (!(entity instanceof ServerPlayer sp) || !powerIdOf(sp).equals("timelord") || passivesOff.contains(sp.getUUID())) return true;
            if (source.is(net.minecraft.tags.DamageTypeTags.BYPASSES_INVULNERABILITY)) return true; // /kill and the void still work
            long now = System.currentTimeMillis();
            if (now < timelordReady.getOrDefault(sp.getUUID(), 0L)) return true;
            ServerLevel rewindFrom = (ServerLevel) sp.level();
            Vec3 rewindStart = sp.position();
            if (!rewind(sp, 10)) return true;
            rewindFx(sp, rewindFrom, rewindStart);
            timelordReady.put(sp.getUUID(), now + 4 * 60 * 1000L);
            sp.setHealth(sp.getMaxHealth());
            fx(sp, MobEffects.RESISTANCE, 5, 3);
            fx(sp, MobEffects.SPEED, 5, 2);
            sp.sendSystemMessage(Component.literal(
                    "\u00a7b\u00a7lTIME REWINDS! \u00a7r\u00a77You step back 10 seconds. (again in 4 minutes)"));
            return false;
        });

        // A real death clears the Timelord's recorded past.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (!(entity instanceof ServerPlayer dead)) return;
            history.remove(dead.getUUID());
            // Gojo's Blue: dying within 8 seconds of being hit by it means you respawn in the Nether.
            Long until = blueMarks.remove(dead.getUUID());
            if (until != null && System.currentTimeMillis() <= until) {
                pendingNether.add(dead.getUUID());
                ((ServerLevel) dead.level()).getServer().getPlayerList().broadcastSystemMessage(Component.literal(
                        "\u00a79\u00a7lBLUE claimed \u00a7r\u00a7e" + dead.getName().getString()
                                + " \u00a77will respawn in the Nether!"), false);
            }
        });

        // Runs the multi-tick particle animations (shockwaves, spirals, beams, wings...).
        ServerTickEvents.END_SERVER_TICK.register(server -> runAnimations());

        ServerTickEvents.END_SERVER_TICK.register(this::tickDomains);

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
            dispatcher.register(Commands.literal("ability").executes(ctx -> useAbility(ctx))
                    .then(Commands.literal("blue").executes(ctx -> useAbility(ctx)))
                    .then(Commands.literal("red").executes(ctx -> useRed(ctx)))
                    .then(Commands.literal("tether").executes(ctx -> useTether(ctx))));
            // /ultimate  (anyone): your power's big move, with a long cooldown
            dispatcher.register(Commands.literal("ultimate").executes(ctx -> useUltimate(ctx)));
            // /domain  (Gojo and Sukuna): Domain Expansion
            dispatcher.register(Commands.literal("domain").executes(ctx -> useDomain(ctx)));
            dispatcher.register(Commands.literal("power")
                        // /power  (anyone)
                        .executes(ctx -> showOwn(ctx))
                        // /power ability  (anyone)
                        .then(Commands.literal("ability").executes(ctx -> useAbility(ctx)))
                        .then(Commands.literal("ultimate").executes(ctx -> useUltimate(ctx)))
                        // /power who  (anyone)
                        .then(Commands.literal("who").executes(ctx -> who(ctx)))
                        // /power list  (anyone)
                        .then(Commands.literal("list").executes(ctx -> listPowers(ctx)))
                        // /power info <power>  (anyone)
                        .then(Commands.literal("info")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(powers.keySet(), builder))
                                        .executes(ctx -> powerInfo(ctx, StringArgumentType.getString(ctx, "name")))))
                        // /power menu, stats, trusted, trust, untrust  (anyone)
                        .then(Commands.literal("menu").executes(ctx -> openPowerMenu(ctx)))
                        // /power ui  (anyone): your character screen
                        .then(Commands.literal("ui").executes(ctx -> openPowerUi(ctx)))
                        .then(Commands.literal("stats").executes(ctx -> showStats(ctx)))
                        .then(Commands.literal("trusted").executes(ctx -> showTrusted(ctx)))
                        .then(Commands.literal("trust")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(ctx -> setTrust(ctx, EntityArgument.getPlayer(ctx, "player"), true))))
                        .then(Commands.literal("untrust")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(ctx -> setTrust(ctx, EntityArgument.getPlayer(ctx, "player"), false))))
                        // /power reload  (operators): re-reads the settings file
                        .then(Commands.literal("reload")
                                .requires(RandomPowersMod::isOp)
                                .executes(ctx -> {
                                    loadSettings();
                                    ctx.getSource().sendSuccess(() -> Component.literal("Power settings reloaded."), true);
                                    return 1;
                                }))
                        // /power cooldowns  (anyone)
                        .then(Commands.literal("cooldowns").executes(ctx -> showCooldowns(ctx)))
                        // /power top  (anyone)
                        .then(Commands.literal("top").executes(ctx -> showTop(ctx)))
                        // /power reroll [player]  (operators)
                        .then(Commands.literal("reroll")
                                .requires(RandomPowersMod::isOp)
                                .executes(ctx -> reroll(ctx, ctx.getSource().getPlayerOrException()))
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(ctx -> reroll(ctx, EntityArgument.getPlayer(ctx, "player")))))
                        // /power give skip [player]  (operators): hands out an Ultimate Skip
                        .then(Commands.literal("give")
                                .requires(RandomPowersMod::isOp)
                                .then(Commands.literal("skip")
                                        .executes(ctx -> giveSkip(ctx, ctx.getSource().getPlayerOrException()))
                                        .then(Commands.argument("player", EntityArgument.player())
                                                .executes(ctx -> giveSkip(ctx, EntityArgument.getPlayer(ctx, "player"))))))
                        // /power rewind  (operators): run back in time right now
                        .then(Commands.literal("rewind")
                                .requires(RandomPowersMod::isOp)
                                .executes(ctx -> forceRewind(ctx.getSource().getPlayerOrException())))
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
        if (burnedOut(p)) return 0;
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
            denyFx(p);
            return 0;
        }
        nextUse.put(p.getUUID(), now + cooldownMillis(p, abilitySeconds(power.id(), ability)));
        statsOf(p.getUUID()).abilities++;
        playersDirty = true;
        ability.action().run(p, ctx.getSource().getServer());
        return 1;
    }

    private int useUltimate(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        if (burnedOut(p)) return 0;
        Power power = powers.get(powerIdOf(p));
        Ultimate ult = power == null ? null : ultimates.get(power.id());
        if (ult == null) {
            ctx.getSource().sendFailure(Component.literal("Your power has no ultimate."));
            return 0;
        }
        long now = System.currentTimeMillis();
        long ready = ultNextUse.getOrDefault(p.getUUID(), 0L);
        if (now < ready) {
            long left = (ready - now + 999) / 1000;
            ctx.getSource().sendFailure(Component.literal(
                    "Ultimate ready in " + (left / 60) + "m " + (left % 60) + "s."));
            denyFx(p);
            return 0;
        }
        ultNextUse.put(p.getUUID(), now + cooldownMillis(p, ultimateSeconds(power.id(), ult)));
        statsOf(p.getUUID()).ultimates++;
        playersDirty = true;
        ult.action().run(p, ctx.getSource().getServer());
        String title = ult.text().substring(0, ult.text().indexOf(':'));
        ctx.getSource().getServer().getPlayerList().broadcastSystemMessage(Component.literal(
                "\u00a7c\u00a7lULTIMATE! \u00a7r\u00a7e" + p.getName().getString()
                        + " \u00a77unleashed \u00a76" + title + "\u00a77!"), false);
        return 1;
    }

    private int powerInfo(CommandContext<CommandSourceStack> ctx, String name) {
        Power power = powers.get(name.toLowerCase());
        if (power == null) {
            ctx.getSource().sendFailure(Component.literal("Unknown power. Use /power list."));
            return 0;
        }
        describePower(ctx.getSource(), power);
        return 1;
    }

    private void describePower(ServerPlayer player, Power power) {
        player.sendSystemMessage(Component.literal(description(power)));
    }

    private void describePower(CommandSourceStack source, Power power) {
        source.sendSuccess(() -> Component.literal(description(power)), false);
    }

    private String description(Power power) {
        StringBuilder sb = new StringBuilder("\u00a76\u00a7l" + power.name());
        sb.append("\n\u00a7a+ ").append(power.upside());
        sb.append("\n\u00a7c- ").append(power.downside());
        Body body = bodies.get(power.id());
        if (body != null) sb.append("\n\u00a7b~ Body: ").append(body.text());
        String passive = passives.get(power.id());
        if (passive != null) sb.append("\n\u00a7d* Passive: ").append(passive);
        Ability ability = abilities.get(power.id());
        if (ability != null) sb.append("\n\u00a7e! /ability: ").append(ability.text());
        Ultimate ult = ultimates.get(power.id());
        if (ult != null) sb.append("\n\u00a7c!! /ultimate: ").append(ult.text());
        return sb.toString();
    }

    private int showCooldowns(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        UUID id = ctx.getSource().getPlayerOrException().getUUID();
        String text = "\u00a7eAbility: " + timeLeft(nextUse.get(id))
                + "\n\u00a7cUltimate: " + timeLeft(ultNextUse.get(id));
        ctx.getSource().sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static String timeLeft(Long readyAt) {
        long left = readyAt == null ? 0L : (readyAt - System.currentTimeMillis() + 999) / 1000;
        if (left <= 0) return "ready";
        return (left / 60) + "m " + (left % 60) + "s";
    }

    /** The five highest-level players who are online. */
    private int showTop(CommandContext<CommandSourceStack> ctx) {
        List<ServerPlayer> online = new ArrayList<>(ctx.getSource().getServer().getPlayerList().getPlayers());
        online.removeIf(p -> !states.containsKey(p.getUUID()));
        online.sort((a, b) -> Integer.compare(states.get(b.getUUID()).xp, states.get(a.getUUID()).xp));
        StringBuilder sb = new StringBuilder("\u00a76Top powers online:");
        for (int i = 0; i < Math.min(5, online.size()); i++) {
            ServerPlayer p = online.get(i);
            State state = states.get(p.getUUID());
            Power power = powers.get(state.powerId);
            if (power == null) continue;
            sb.append("\n\u00a7e").append(i + 1).append(". ").append(p.getName().getString())
                    .append(" \u00a77- ").append(power.name()).append(", level ").append(state.level);
        }
        ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
        return 1;
    }

    private int who(CommandContext<CommandSourceStack> ctx) {
        StringBuilder sb = new StringBuilder("\u00a76Who has what:");
        for (ServerPlayer p : ctx.getSource().getServer().getPlayerList().getPlayers()) {
            Power power = powers.get(powerIdOf(p));
            sb.append("\n\u00a7e").append(p.getName().getString()).append(" \u00a77- \u00a7f")
              .append(power == null ? "none" : power.name())
              .append(" \u00a77Lv ").append(states.get(p.getUUID()) == null ? 1 : states.get(p.getUUID()).level);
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
        Power power = doReroll(target, ctx.getSource().getServer());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "Rerolled " + target.getName().getString() + " into " + power.name()), true);
        return 1;
    }

    /** Rerolls a player into a different power. Used by /power reroll and the Reroll Power core. */
    private Power doReroll(ServerPlayer target, MinecraftServer server) {
        State state = states.computeIfAbsent(target.getUUID(), k -> new State());
        clearEffects(target, state);
        nextUse.remove(target.getUUID());
        ultNextUse.remove(target.getUUID());
        state.powerId = randomPower(state.powerId).id();
        save();
        Power power = powers.get(state.powerId);
        refreshHiddenArmor(server);
        resyncArmor(server, target);
        apply(target, power);
        applyBody(target, power);
        passiveTick(target, power);
        announce(target, power, false);
        showTitle(target, power, false);
        onNewPower(target, power, server);
        return power;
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
        ultNextUse.remove(target.getUUID());
        state.powerId = power.id();
        save();
        refreshHiddenArmor(ctx.getSource().getServer());
        resyncArmor(ctx.getSource().getServer(), target);
        apply(target, power);
        applyBody(target, power);
        passiveTick(target, power);
        announce(target, power, false);
        showTitle(target, power, false);
        onNewPower(target, power, ctx.getSource().getServer());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "Set " + target.getName().getString() + " to " + power.name()), true);
        return 1;
    }

    // ================================================== particles, sounds & animations

    /** Look and sound of one power. main = shockwave ring, accent = spiral and impact bursts. */
    private record Theme(ParticleOptions main, ParticleOptions accent, SoundEvent cast, float pitch, SoundEvent ult) {}

    /** A multi-tick visual: step(tick) runs once per server tick for `duration` ticks. */
    private static final class Anim {
        final int duration;
        final IntConsumer step;
        int tick = 0;

        Anim(int duration, IntConsumer step) {
            this.duration = duration;
            this.step = step;
        }
    }

    private static final double TAU = Math.PI * 2.0;
    private final Map<String, Theme> themes = new HashMap<>();
    private final List<Anim> anims = new ArrayList<>();
    private final Theme defaultTheme = new Theme(ParticleTypes.END_ROD, ParticleTypes.ENCHANTED_HIT,
            SoundEvents.EVOKER_CAST_SPELL, 1.0F, SoundEvents.BEACON_ACTIVATE);

    // ---- low level helpers

    private static void sound(ServerLevel level, double x, double y, double z, SoundEvent sound, float volume, float pitch) {
        level.playSound(null, x, y, z, sound, SoundSource.PLAYERS, volume, pitch);
    }

    /** UI cue (ready, level up, deny...). Played at the player's position. */
    private static void cue(ServerPlayer p, SoundEvent sound, float volume, float pitch) {
        sound((ServerLevel) p.level(), p.getX(), p.getY(), p.getZ(), sound, volume, pitch);
    }

    private static void burst(ServerLevel level, ParticleOptions type, double x, double y, double z,
                              int count, double spread, double speed) {
        level.sendParticles(type, x, y, z, count, spread, spread, spread, speed);
    }

    private static void dot(ServerLevel level, ParticleOptions type, double x, double y, double z) {
        level.sendParticles(type, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
    }

    private static void ring(ServerLevel level, ParticleOptions type, double cx, double cy, double cz,
                             double radius, int points) {
        for (int i = 0; i < points; i++) {
            double a = TAU * i / points;
            dot(level, type, cx + Math.cos(a) * radius, cy, cz + Math.sin(a) * radius);
        }
    }

    private static void line(ServerLevel level, ParticleOptions type, Vec3 a, Vec3 b, double spacing) {
        Vec3 d = b.subtract(a);
        double len = d.length();
        if (len < 0.01) return;
        int steps = (int) Math.max(1, Math.min(120, len / spacing));
        for (int i = 0; i <= steps; i++) {
            Vec3 pt = a.add(d.scale(i / (double) steps));
            dot(level, type, pt.x, pt.y, pt.z);
        }
    }

    private static Vec3 mid(Entity e) {
        return new Vec3(e.getX(), e.getY() + e.getBbHeight() * 0.5, e.getZ());
    }

    private void animate(int duration, IntConsumer step) {
        if (anims.size() < 300) anims.add(new Anim(duration, step));
    }

    private void runAnimations() {
        if (anims.isEmpty()) return;
        for (Anim a : new ArrayList<>(anims)) {
            try {
                a.step.accept(a.tick);
            } catch (RuntimeException e) {
                a.tick = a.duration; // never let a visual crash the server
            }
            if (++a.tick >= a.duration) anims.remove(a);
        }
    }

    private Theme themeOf(String id) {
        return themes.getOrDefault(id, defaultTheme);
    }

    // ---- ability / ultimate wrapper

    /** Wraps an ability or ultimate so it plays its cast animation and sound, plus a teleport trail if it moved you. */
    private Action withFx(String powerId, boolean ult, Action action) {
        return (p, server) -> {
            ServerLevel fromLevel = (ServerLevel) p.level();
            Vec3 from = p.position();
            castFx(p, powerId, ult);
            action.run(p, server);
            if (p.isAlive() && (p.level() != fromLevel || p.position().distanceToSqr(from) >= 9.0)) {
                teleportFx(fromLevel, from, p, powerId);
            }
        };
    }

    /** The cast: arm swing, sound, an expanding shockwave ring, a rising spiral, and bursts on whatever it passes. */
    private void castFx(ServerPlayer p, String id, boolean ult) {
        Theme t = themeOf(id);
        ServerLevel level = (ServerLevel) p.level();
        double x = p.getX();
        double y = p.getY();
        double z = p.getZ();

        castSound(p, level, x, y, z, t.cast(), ult ? 1.5F : 1.0F, t.pitch());
        if (ult) {
            castSound(p, level, x, y, z, t.ult(), 2.0F, t.pitch());
            castSound(p, level, x, y, z, SoundEvents.LIGHTNING_BOLT_THUNDER, 1.0F, 1.1F);
            burst(level, ParticleTypes.FIREWORK, x, y + 1.0, z, 40, 0.8, 0.15);
        } else {
            burst(level, t.accent(), x, y + 1.0, z, 12, 0.5, 0.08);
        }

        double maxR = ult ? 14.0 : 7.0;
        int dur = ult ? 26 : 14;
        int arms = ult ? 3 : 2;
        List<LivingEntity> targets = new ArrayList<>(
                level.getEntitiesOfClass(LivingEntity.class, p.getBoundingBox().inflate(maxR)));
        targets.remove(p);

        animate(dur, tick -> {
            double prev = maxR * tick / dur;
            double r = maxR * (tick + 1) / dur;
            double cx = p.getX();
            double cz = p.getZ();
            ring(level, t.main(), cx, p.getY() + 0.15, cz, r, ult ? 56 : 32);
            if (ult) {
                ring(level, t.accent(), cx, p.getY() + 0.15 + (tick + 1) * 0.12, cz, r * 0.6, 36);
                if (tick % 2 == 0) {
                    for (int h = 0; h < 16; h++) {
                        level.sendParticles(ParticleTypes.END_ROD, cx, p.getY() + h * 0.5, cz, 1, 0.15, 0.0, 0.15, 0.01);
                    }
                }
            }
            for (int arm = 0; arm < arms; arm++) {
                double a = tick * 0.55 + arm * TAU / arms;
                double h = (tick % 10) * 0.22;
                dot(level, t.accent(), cx + Math.cos(a) * 0.9, p.getY() + h, cz + Math.sin(a) * 0.9);
            }
            for (LivingEntity e : targets) {
                double d = Math.hypot(e.getX() - cx, e.getZ() - cz);
                if (d > prev && d <= r) {
                    Vec3 m = mid(e);
                    burst(level, t.accent(), m.x, m.y, m.z, ult ? 14 : 8, 0.35, 0.05);
                    castSound(p, level, m.x, m.y, m.z, SoundEvents.AMETHYST_BLOCK_CHIME, 0.7F, 0.8F + (float) (d / maxR));
                }
            }
        });

        switch (id) {
            case "angel" -> wings(p, ParticleTypes.END_ROD, ult ? 40 : 16);
            case "phoenix" -> wings(p, ParticleTypes.FLAME, ult ? 40 : 16);
            case "dragon" -> {
                if (ult) wings(p, ParticleTypes.WITCH, 40);
            }
            default -> { }
        }
    }

    /** Teleport trail: portal bursts at both ends and a line of particles that draws itself between them. */
    private void teleportFx(ServerLevel fromLevel, Vec3 from, ServerPlayer p, String id) {
        Theme t = themeOf(id);
        ServerLevel toLevel = (ServerLevel) p.level();
        Vec3 to = p.position();
        sound(fromLevel, from.x, from.y, from.z, SoundEvents.ENDERMAN_TELEPORT, 1.0F, 1.0F);
        sound(toLevel, to.x, to.y, to.z, SoundEvents.ENDERMAN_TELEPORT, 1.0F, 1.25F);
        burst(fromLevel, ParticleTypes.PORTAL, from.x, from.y + 1.0, from.z, 30, 0.4, 0.6);
        burst(fromLevel, t.accent(), from.x, from.y + 1.0, from.z, 14, 0.4, 0.05);
        burst(toLevel, ParticleTypes.PORTAL, to.x, to.y + 1.0, to.z, 30, 0.4, 0.6);
        burst(toLevel, t.accent(), to.x, to.y + 1.0, to.z, 14, 0.4, 0.05);
        if (fromLevel != toLevel) return;
        Vec3 a = from.add(0.0, 1.0, 0.0);
        Vec3 b = to.add(0.0, 1.0, 0.0);
        int segs = 6;
        animate(segs, tick -> {
            Vec3 s = a.add(b.subtract(a).scale(tick / (double) segs));
            Vec3 e = a.add(b.subtract(a).scale((tick + 1) / (double) segs));
            line(toLevel, t.main(), s, e, 0.6);
        });
    }

    /** Flame / feather wings that flap behind a player. */
    private void wings(ServerPlayer p, ParticleOptions type, int duration) {
        ServerLevel level = (ServerLevel) p.level();
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_DRAGON_FLAP, 1.0F, 1.2F);
        animate(duration, tick -> {
            double yaw = Math.toRadians(p.getYRot());
            double fwdX = -Math.sin(yaw);
            double fwdZ = Math.cos(yaw);
            double rightX = -Math.cos(yaw);
            double rightZ = -Math.sin(yaw);
            double flap = Math.sin(tick * 0.45) * 0.35;
            double grow = Math.min(1.0, (tick + 1) / 8.0);
            if (tick % 9 == 0) sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_DRAGON_FLAP, 0.5F, 1.5F);
            for (int side = -1; side <= 1; side += 2) {
                for (int i = 0; i <= 10; i++) {
                    double u = i / 10.0;
                    double out = (0.35 + u * 2.2) * grow;
                    double up = p.getY() + p.getBbHeight() * 0.7 + Math.sin(u * Math.PI) * (0.9 + flap) - u * 0.4;
                    dot(level, type, p.getX() + side * rightX * out - fwdX * 0.35, up,
                            p.getZ() + side * rightZ * out - fwdZ * 0.35);
                }
            }
        });
    }

    // ---- passive / reaction effects

    /** A soft aura around you every second. Gets thicker with power level. Skipped while invisible. */
    private void ambientFx(ServerPlayer p, Power power) {
        if (p.isInvisible() || !p.isAlive()) return;
        String id = power.id();
        Theme t = themes.get(id);
        if (t == null) return;
        State st = states.get(p.getUUID());
        int lvl = st == null ? 1 : st.level;
        ServerLevel level = (ServerLevel) p.level();
        double w = Math.max(0.6, p.getBbWidth() * 1.2);
        int count = 2 + lvl * 2;
        for (int i = 0; i < count; i++) {
            double a = random.nextDouble() * TAU;
            double r = w * (0.7 + random.nextDouble() * 0.4);
            level.sendParticles(t.accent(), p.getX() + Math.cos(a) * r, p.getY() + random.nextDouble() * p.getBbHeight(),
                    p.getZ() + Math.sin(a) * r, 1, 0.0, 0.05, 0.0, 0.01);
        }
        if (lvl >= 5) ring(level, t.main(), p.getX(), p.getY() + 0.1, p.getZ(), w, 14);
        switch (id) {
            case "frost" -> {
                for (int i = 0; i < 8; i++) {
                    double a = random.nextDouble() * TAU;
                    double r = 1.0 + random.nextDouble() * 3.0;
                    dot(level, ParticleTypes.SNOWFLAKE, p.getX() + Math.cos(a) * r, p.getY() + random.nextDouble() * 2.0,
                            p.getZ() + Math.sin(a) * r);
                }
            }
            case "berserker" -> {
                if (p.getHealth() <= 6.0F) burst(level, ParticleTypes.ANGRY_VILLAGER, p.getX(), p.getY() + 1.8, p.getZ(), 3, 0.4, 0.0);
            }
            case "monk" -> {
                if (p.isShiftKeyDown()) burst(level, ParticleTypes.HAPPY_VILLAGER, p.getX(), p.getY() + 1.0, p.getZ(), 6, 0.6, 0.0);
            }
            case "dragon" -> {
                if (random.nextInt(4) == 0) sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_DRAGON_FLAP, 0.4F, 1.0F);
            }
            default -> { }
        }
    }

    /** Impact burst where a power-user lands a hit. */
    private void hitFx(ServerPlayer sp, Entity target, String id) {
        Theme t = themes.get(id);
        if (t == null) return;
        ServerLevel level = (ServerLevel) sp.level();
        Vec3 m = mid(target);
        burst(level, t.accent(), m.x, m.y, m.z, 6, 0.3, 0.05);
        switch (id) {
            case "fire_walker", "dragon" -> sound(level, m.x, m.y, m.z, SoundEvents.FIRECHARGE_USE, 0.5F, 1.2F);
            case "frost" -> sound(level, m.x, m.y, m.z, SoundEvents.GLASS_BREAK, 0.4F, 1.6F);
            case "samurai", "ninja", "sukuna" -> sound(level, m.x, m.y, m.z, SoundEvents.PLAYER_ATTACK_SWEEP, 0.7F, 1.4F);
            default -> { }
        }
    }

    /** Small flash when a power-user takes a hit and their passive kicks in. */
    private void hurtFx(ServerPlayer sp) {
        Theme t = themeOf(powerIdOf(sp));
        burst((ServerLevel) sp.level(), t.accent(), sp.getX(), sp.getY() + sp.getBbHeight() * 0.6, sp.getZ(), 8, 0.4, 0.05);
    }

    /** Pop on the victim, plus a reward flourish on the killer. */
    private void killFx(ServerPlayer killer, Entity victim, String id) {
        ServerLevel level = (ServerLevel) killer.level();
        Theme t = themes.get(id);
        Vec3 m = mid(victim);
        burst(level, t == null ? ParticleTypes.POOF : t.accent(), m.x, m.y, m.z, 14, 0.4, 0.08);
        switch (id) {
            case "wolverine", "vampire", "necromancer", "hunter", "sukuna" -> {
                burst(level, ParticleTypes.HEART, killer.getX(), killer.getY() + 1.8, killer.getZ(), 5, 0.4, 0.0);
                sound(level, killer.getX(), killer.getY(), killer.getZ(), SoundEvents.AMETHYST_BLOCK_RESONATE, 0.8F, 1.3F);
            }
            case "berserker" -> {
                burst(level, ParticleTypes.ANGRY_VILLAGER, killer.getX(), killer.getY() + 1.8, killer.getZ(), 8, 0.5, 0.0);
                sound(level, killer.getX(), killer.getY(), killer.getZ(), SoundEvents.RAVAGER_ROAR, 0.6F, 1.5F);
            }
            case "lucky_charm", "merchant", "gambler" -> {
                burst(level, ParticleTypes.HAPPY_VILLAGER, killer.getX(), killer.getY() + 1.2, killer.getZ(), 10, 0.5, 0.0);
                sound(level, killer.getX(), killer.getY(), killer.getZ(), SoundEvents.EXPERIENCE_ORB_PICKUP, 0.8F, 1.0F);
            }
            default -> { }
        }
    }

    private void stormFx(ServerPlayer sp) {
        ServerLevel level = (ServerLevel) sp.level();
        sound(level, sp.getX(), sp.getY(), sp.getZ(), SoundEvents.LIGHTNING_BOLT_IMPACT, 0.7F, 1.5F);
        ring(level, ParticleTypes.ELECTRIC_SPARK, sp.getX(), sp.getY() + 0.2, sp.getZ(), 4.0, 40);
        burst(level, ParticleTypes.ELECTRIC_SPARK, sp.getX(), sp.getY() + 1.0, sp.getZ(), 30, 0.8, 0.3);
    }

    /** Gojo's Infinity stopping an arrow. */
    private void infinityFx(ServerPlayer sp) {
        ServerLevel level = (ServerLevel) sp.level();
        ring(level, ParticleTypes.END_ROD, sp.getX(), sp.getY() + 1.0, sp.getZ(), 1.3, 24);
        burst(level, ParticleTypes.ENCHANTED_HIT, sp.getX(), sp.getY() + 1.0, sp.getZ(), 10, 0.6, 0.1);
        sound(level, sp.getX(), sp.getY(), sp.getZ(), SoundEvents.AMETHYST_BLOCK_CHIME, 1.0F, 1.8F);
    }

    // ---- big moments

    private void levelUpFx(ServerPlayer p, boolean max) {
        ServerLevel level = (ServerLevel) p.level();
        cue(p, SoundEvents.PLAYER_LEVELUP, 1.0F, max ? 0.8F : 1.0F);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.PLAYER_LEVELUP, 0.8F, 1.0F);
        animate(30, tick -> {
            double h = tick * 0.08;
            for (int arm = 0; arm < 2; arm++) {
                double a = tick * 0.5 + arm * Math.PI;
                dot(level, ParticleTypes.TOTEM_OF_UNDYING, p.getX() + Math.cos(a), p.getY() + h, p.getZ() + Math.sin(a));
            }
            if (tick == 29) burst(level, ParticleTypes.TOTEM_OF_UNDYING, p.getX(), p.getY() + 2.4, p.getZ(), 30, 0.6, 0.3);
        });
        if (max) {
            cue(p, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1.0F, 1.0F);
            burst(level, ParticleTypes.FIREWORK, p.getX(), p.getY() + 1.0, p.getZ(), 60, 1.0, 0.25);
            sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_DRAGON_GROWL, 0.5F, 1.4F);
        }
    }

    private void levelLossFx(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        burst(level, ParticleTypes.SMOKE, p.getX(), p.getY() + 1.0, p.getZ(), 25, 0.5, 0.05);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.ANVIL_LAND, 0.6F, 0.6F);
    }

    /** Join / reroll popup: a swirl of power plus a fanfare only the player hears. */
    private void titleFx(ServerPlayer player, Power power, boolean returning) {
        boolean special = isRare(power.id()) || isEpic(power.id());
        Theme t = themeOf(power.id());
        ServerLevel level = (ServerLevel) player.level();
        if (special) {
            cue(player, SoundEvents.ENDER_DRAGON_GROWL, 0.7F, 1.0F);
        } else {
            cue(player, SoundEvents.PLAYER_LEVELUP, 1.0F, returning ? 1.3F : 0.9F);
        }
        if (returning) {
            burst(level, t.accent(), player.getX(), player.getY() + 1.0, player.getZ(), 14, 0.6, 0.05);
            return;
        }
        cue(player, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 0.8F, 1.0F);
        sound(level, player.getX(), player.getY(), player.getZ(), t.ult(), 1.0F, t.pitch());
        animate(36, tick -> {
            double f = 1.0 - tick / 36.0;
            for (int arm = 0; arm < 3; arm++) {
                double a = tick * 0.45 + arm * TAU / 3.0;
                double r = 0.4 + 2.2 * f;
                double y = player.getY() + (tick / 36.0) * 2.2;
                dot(level, ParticleTypes.ENCHANT, player.getX() + Math.cos(a) * r, y, player.getZ() + Math.sin(a) * r);
                dot(level, t.main(), player.getX() + Math.cos(a + 1.0) * r, y, player.getZ() + Math.sin(a + 1.0) * r);
            }
            if (tick == 35) {
                burst(level, t.accent(), player.getX(), player.getY() + 1.2, player.getZ(), 50, 0.8, 0.25);
                burst(level, ParticleTypes.END_ROD, player.getX(), player.getY() + 1.2, player.getZ(), 30, 0.5, 0.2);
            }
        });
    }

    /** Cracking a Reroll Power core. */
    private void crackFx(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.GLASS_BREAK, 1.0F, 0.6F);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.TOTEM_USE, 0.8F, 1.2F);
        burst(level, ParticleTypes.ENCHANTED_HIT, p.getX(), p.getY() + 1.2, p.getZ(), 40, 0.7, 0.3);
        burst(level, ParticleTypes.END_ROD, p.getX(), p.getY() + 1.2, p.getZ(), 25, 0.5, 0.25);
    }

    /** Phoenix: rise from the ashes. */
    private void phoenixFx(ServerPlayer sp) {
        ServerLevel level = (ServerLevel) sp.level();
        sound(level, sp.getX(), sp.getY(), sp.getZ(), SoundEvents.TOTEM_USE, 1.2F, 1.0F);
        sound(level, sp.getX(), sp.getY(), sp.getZ(), SoundEvents.BLAZE_SHOOT, 1.2F, 0.7F);
        burst(level, ParticleTypes.FIREWORK, sp.getX(), sp.getY() + 1.0, sp.getZ(), 50, 0.8, 0.3);
        wings(sp, ParticleTypes.FLAME, 36);
        animate(30, tick -> {
            for (int arm = 0; arm < 2; arm++) {
                double a = tick * 0.6 + arm * Math.PI;
                double r = 0.5 + tick * 0.05;
                dot(level, ParticleTypes.FLAME, sp.getX() + Math.cos(a) * r, sp.getY() + tick * 0.1, sp.getZ() + Math.sin(a) * r);
            }
            ring(level, ParticleTypes.FLAME, sp.getX(), sp.getY() + 0.1, sp.getZ(), 6.0 * (tick + 1) / 30.0, 30);
        });
    }

    /** Timelord: a clock hand spins backwards while you snap back through time. */
    // -------------------------------------------------------------- Mandom (Timelord)

    private record Moment(LivingEntity entity, ServerLevel level, Vec3 pos, float yaw, float pitch, float health) {}

    /** Timelord -> the last 6 seconds, four frames a second. */
    private final Map<UUID, Deque<List<Moment>>> mandomPast = new HashMap<>();

    private void recordMandom(MinecraftServer server) {
        if (server.getTickCount() % 5 != 0 || server.tickRateManager().isFrozen()) return;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (!powerIdOf(p).equals("timelord") || !p.isAlive()) {
                mandomPast.remove(p.getUUID());
                continue;
            }
            List<Moment> frame = new ArrayList<>();
            frame.add(moment(p));
            // every player on the server, at any distance and in any dimension
            for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                if (other != p && other.isAlive()) frame.add(moment(other));
            }
            // plus the other creatures within 48 blocks of the Timelord
            for (LivingEntity e : everyone(p, 48.0)) {
                if (!(e instanceof ServerPlayer)) frame.add(moment(e));
            }
            Deque<List<Moment>> past = mandomPast.computeIfAbsent(p.getUUID(), k -> new ArrayDeque<>());
            past.addLast(frame);
            while (past.size() > 25) past.removeFirst();
        }
    }

    private Moment moment(LivingEntity e) {
        return new Moment(e, (ServerLevel) e.level(), e.position(), e.getYRot(), e.getXRot(), e.getHealth());
    }

    private void mandom(ServerPlayer p) {
        Deque<List<Moment>> past = mandomPast.get(p.getUUID());
        if (past == null || past.isEmpty()) {
            p.sendSystemMessage(Component.literal("\u00a77Your watch needs a moment."));
            nextUse.remove(p.getUUID()); // nothing happened, so no cooldown
            return;
        }
        for (Moment m : past.peekFirst()) {
            LivingEntity e = m.entity();
            if (e.isRemoved() || !e.isAlive() || e.isSpectator()) continue; // the dead stay dead
            e.teleportTo(m.level(), m.pos().x, m.pos().y, m.pos().z, Set.of(), m.yaw(), m.pitch(), true);
            e.setDeltaMovement(Vec3.ZERO);
            e.setHealth(Math.min(m.health(), e.getMaxHealth()));
            if (e instanceof ServerPlayer other) {
                other.sendSystemMessage(Component.literal("\u00a76\u00a7lMandom! \u00a77Time went back 6 seconds."));
                sound(m.level(), m.pos().x, m.pos().y, m.pos().z, SoundEvents.BEACON_DEACTIVATE, 1.0F, 1.8F);
            }
            burst(m.level(), ParticleTypes.ENCHANT, m.pos().x, m.pos().y + 1.0, m.pos().z, 25, 0.4, 0.5);
        }
        past.clear();
    }

    private void quickDraw(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        Vec3 eye = p.getEyePosition();
        Vec3 look = p.getLookAngle();
        LivingEntity target = null;
        double best = 30.0;
        for (LivingEntity e : nearby(p, 30.0)) {
            Vec3 to = e.position().add(0.0, e.getBbHeight() / 2.0, 0.0).subtract(eye);
            double distance = to.length();
            if (distance < best && to.normalize().dot(look) > 0.97 && p.hasLineOfSight(e)) {
                target = e;
                best = distance;
            }
        }
        double reach = target == null ? 30.0 : best;
        for (double d = 1.0; d < reach; d += 0.5) {
            Vec3 at = eye.add(look.scale(d));
            level.sendParticles(ParticleTypes.CRIT, at.x, at.y - 0.2, at.z, 1, 0.0, 0.0, 0.0, 0.0);
        }
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.FIREWORK_ROCKET_BLAST, 2.0F, 0.7F);
        if (target != null) target.hurtServer(level, level.damageSources().indirectMagic(p, p), 16.0F);
    }

    private void rewindFx(ServerPlayer sp, ServerLevel fromLevel, Vec3 from) {
        ServerLevel level = (ServerLevel) sp.level();
        sound(level, sp.getX(), sp.getY(), sp.getZ(), SoundEvents.BEACON_DEACTIVATE, 1.2F, 2.0F);
        teleportFx(fromLevel, from, sp, "timelord");
        animate(24, tick -> {
            double a = -tick * 0.55;
            double cx = sp.getX();
            double cy = sp.getY() + 1.0;
            double cz = sp.getZ();
            ring(level, ParticleTypes.REVERSE_PORTAL, cx, cy, cz, 1.6, 24);
            line(level, ParticleTypes.END_ROD, new Vec3(cx, cy, cz),
                    new Vec3(cx + Math.cos(a) * 1.6, cy, cz + Math.sin(a) * 1.6), 0.25);
            if (tick % 6 == 0) sound(level, cx, cy, cz, SoundEvents.AMETHYST_BLOCK_CHIME, 0.7F, 2.0F - tick / 24.0F);
        });
    }

    // ---- Gojo techniques

    /** Blue: everything is sucked toward a glowing blue orb. */
    private void blueFx(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.ILLUSIONER_CAST_SPELL, 1.5F, 0.6F);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.BEACON_POWER_SELECT, 1.2F, 0.5F);
        List<Vec3> starts = new ArrayList<>();
        for (LivingEntity e : nearby(p, 14.0)) {
            if (e.distanceToSqr(p) <= 14.0 * 14.0) starts.add(mid(e));
        }
        int dur = 16;
        animate(dur, tick -> {
            double f = 1.0 - tick / (double) dur;
            Vec3 c = p.getEyePosition().add(p.getLookAngle().scale(1.5));
            burst(level, ParticleTypes.SOUL_FIRE_FLAME, c.x, c.y, c.z, 4, 0.15, 0.02);
            burst(level, ParticleTypes.ELECTRIC_SPARK, c.x, c.y, c.z, 3, 0.25, 0.1);
            for (int k = 0; k < 24; k++) {
                double a = tick * 0.6 + k * TAU / 24.0;
                double r = 10.0 * f;
                dot(level, ParticleTypes.SOUL_FIRE_FLAME, p.getX() + Math.cos(a) * r,
                        p.getY() + 1.0 + Math.sin(a * 2.0) * 0.6, p.getZ() + Math.sin(a) * r);
            }
            Vec3 target = new Vec3(p.getX(), p.getY() + 1.0, p.getZ());
            for (Vec3 s : starts) {
                Vec3 pos = s.add(target.subtract(s).scale(tick / (double) dur));
                burst(level, ParticleTypes.SOUL_FIRE_FLAME, pos.x, pos.y, pos.z, 2, 0.1, 0.01);
            }
            if (tick == dur - 1) {
                burst(level, ParticleTypes.SOUL_FIRE_FLAME, target.x, target.y, target.z, 40, 0.8, 0.12);
                sound(level, target.x, target.y, target.z, SoundEvents.LIGHTNING_BOLT_IMPACT, 0.8F, 0.6F);
            }
        });
    }

    /** Red: a violent red shockwave. */
    private void redFx(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.GHAST_SHOOT, 1.5F, 0.7F);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.LIGHTNING_BOLT_IMPACT, 1.2F, 0.9F);
        burst(level, ParticleTypes.EXPLOSION, p.getX(), p.getY() + 1.0, p.getZ(), 3, 1.5, 0.0);
        animate(12, tick -> {
            double r = 12.0 * (tick + 1) / 12.0;
            ring(level, ParticleTypes.FLAME, p.getX(), p.getY() + 0.3, p.getZ(), r, 48);
            ring(level, ParticleTypes.CRIT, p.getX(), p.getY() + 1.0, p.getZ(), r * 0.8, 32);
            ring(level, ParticleTypes.SMOKE, p.getX(), p.getY() + 0.1, p.getZ(), r * 0.6, 24);
        });
    }

    // ---- Sukuna

    /** Malevolent Shrine: a domain full of invisible slashes. */
    private void shrineFx(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.WARDEN_SONIC_BOOM, 1.5F, 0.6F);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.WITHER_SPAWN, 1.2F, 0.7F);
        animate(30, tick -> {
            double cx = p.getX();
            double cy = p.getY();
            double cz = p.getZ();
            if (tick % 5 == 0) ring(level, ParticleTypes.FLAME, cx, cy + 0.2, cz, 20.0, 80);
            for (int i = 0; i < 14; i++) {
                double a = random.nextDouble() * TAU;
                double r = random.nextDouble() * 20.0;
                double y = cy + 0.5 + random.nextDouble() * 2.5;
                dot(level, ParticleTypes.SWEEP_ATTACK, cx + Math.cos(a) * r, y, cz + Math.sin(a) * r);
                dot(level, ParticleTypes.CRIT, cx + Math.cos(a) * r, y, cz + Math.sin(a) * r);
            }
            if (tick % 6 == 0) sound(level, cx, cy, cz, SoundEvents.PLAYER_ATTACK_SWEEP, 1.0F, 0.5F + random.nextFloat() * 0.4F);
        });
    }

    // ---- Yandere

    private void heartsAround(ServerPlayer target) {
        burst((ServerLevel) target.level(), ParticleTypes.HEART, target.getX(), target.getY() + target.getBbHeight() + 0.2,
                target.getZ(), 3, 0.5, 0.0);
    }

    /** Choosing a Darling: hearts for the Yandere, a creepy heartbeat only the Darling hears. */
    private void darlingFx(ServerPlayer yandere, ServerPlayer darling) {
        ServerLevel level = (ServerLevel) darling.level();
        burst(level, ParticleTypes.HEART, darling.getX(), darling.getY() + 1.5, darling.getZ(), 12, 0.6, 0.0);
        burst((ServerLevel) yandere.level(), ParticleTypes.HEART, yandere.getX(), yandere.getY() + 1.5, yandere.getZ(), 8, 0.5, 0.0);
        cue(darling, SoundEvents.WARDEN_HEARTBEAT, 1.5F, 1.0F);
        cue(yandere, SoundEvents.AMETHYST_BLOCK_CHIME, 1.0F, 0.6F);
        animate(20, tick -> {
            if (!darling.isAlive()) return;
            ring((ServerLevel) darling.level(), ParticleTypes.HEART, darling.getX(), darling.getY() + 0.5 + tick * 0.1,
                    darling.getZ(), 1.2, 6);
        });
    }

    // ---- UI cues (only the player hears these)

    private void readyFx(ServerPlayer p, boolean ult) {
        ServerLevel level = (ServerLevel) p.level();
        if (ult) {
            cue(p, SoundEvents.BEACON_POWER_SELECT, 1.0F, 1.2F);
            burst(level, ParticleTypes.ENCHANT, p.getX(), p.getY() + 1.0, p.getZ(), 30, 0.7, 0.6);
        } else {
            cue(p, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.8F, 1.6F);
            burst(level, ParticleTypes.HAPPY_VILLAGER, p.getX(), p.getY() + 1.0, p.getZ(), 6, 0.5, 0.0);
        }
    }

    private void denyFx(ServerPlayer p) {
        cue(p, SoundEvents.VILLAGER_NO, 0.8F, 1.0F);
    }

    // ---- per power look & sound

    private void theme(String id, ParticleOptions main, ParticleOptions accent, SoundEvent cast, float pitch, SoundEvent ult) {
        themes.put(id, new Theme(main, accent, cast, pitch, ult));
    }

    private void registerEffects() {
        //                                    ring                      spiral / impact              cast sound                         pitch  ultimate sound
        theme("speedster",   ParticleTypes.CLOUD,           ParticleTypes.ELECTRIC_SPARK,   SoundEvents.FIREWORK_ROCKET_LAUNCH, 1.5F, SoundEvents.BEACON_ACTIVATE);
        theme("kangaroo",    ParticleTypes.CLOUD,           ParticleTypes.POOF,             SoundEvents.SLIME_JUMP,             1.0F, SoundEvents.BEACON_ACTIVATE);
        theme("tank",        ParticleTypes.CRIT,            ParticleTypes.ENCHANTED_HIT,    SoundEvents.ANVIL_LAND,             0.7F, SoundEvents.BEACON_ACTIVATE);
        theme("cat_eyes",    ParticleTypes.CRIT,            ParticleTypes.END_ROD,          SoundEvents.PLAYER_ATTACK_SWEEP,    1.3F, SoundEvents.BEACON_POWER_SELECT);
        theme("aquaman",     ParticleTypes.SPLASH,          ParticleTypes.BUBBLE,           SoundEvents.DOLPHIN_SPLASH,         1.0F, SoundEvents.CONDUIT_ACTIVATE);
        theme("fire_walker", ParticleTypes.FLAME,           ParticleTypes.LAVA,             SoundEvents.BLAZE_SHOOT,            1.0F, SoundEvents.GHAST_SHOOT);
        theme("hulk",        ParticleTypes.POOF,            ParticleTypes.ANGRY_VILLAGER,   SoundEvents.RAVAGER_ROAR,           0.8F, SoundEvents.LIGHTNING_BOLT_IMPACT);
        theme("wolverine",   ParticleTypes.CRIT,            ParticleTypes.SWEEP_ATTACK,     SoundEvents.PLAYER_ATTACK_SWEEP,    0.8F, SoundEvents.RAVAGER_ROAR);
        theme("ghost",       ParticleTypes.SOUL,            ParticleTypes.SCULK_SOUL,       SoundEvents.VEX_CHARGE,             0.8F, SoundEvents.ELDER_GUARDIAN_CURSE);
        theme("lucky_charm", ParticleTypes.HAPPY_VILLAGER,  ParticleTypes.END_ROD,          SoundEvents.EXPERIENCE_ORB_PICKUP,  1.2F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);
        theme("cheetah",     ParticleTypes.CLOUD,           ParticleTypes.CRIT,             SoundEvents.FIREWORK_ROCKET_LAUNCH, 1.2F, SoundEvents.BEACON_POWER_SELECT);
        theme("rabbit",      ParticleTypes.CLOUD,           ParticleTypes.COMPOSTER,        SoundEvents.RABBIT_JUMP,            1.0F, SoundEvents.FIREWORK_ROCKET_BLAST);
        theme("miner",       ParticleTypes.CRIT,            ParticleTypes.ENCHANTED_HIT,    SoundEvents.AMETHYST_BLOCK_CHIME,   0.8F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);
        theme("berserker",   ParticleTypes.ANGRY_VILLAGER,  ParticleTypes.CRIT,             SoundEvents.RAVAGER_ROAR,           1.2F, SoundEvents.ENDER_DRAGON_GROWL);
        theme("turtle",      ParticleTypes.CLOUD,           ParticleTypes.SPLASH,           SoundEvents.ANVIL_LAND,             0.6F, SoundEvents.BEACON_ACTIVATE);
        theme("plant",       ParticleTypes.HAPPY_VILLAGER,  ParticleTypes.COMPOSTER,        SoundEvents.BONE_MEAL_USE,          1.0F, SoundEvents.AMETHYST_BLOCK_RESONATE);
        theme("phoenix",     ParticleTypes.FLAME,           ParticleTypes.FIREWORK,         SoundEvents.BLAZE_SHOOT,            1.2F, SoundEvents.TOTEM_USE);
        theme("merchant",    ParticleTypes.HAPPY_VILLAGER,  ParticleTypes.GLOW,             SoundEvents.VILLAGER_TRADE,         1.0F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);
        theme("monk",        ParticleTypes.END_ROD,         ParticleTypes.HAPPY_VILLAGER,   SoundEvents.AMETHYST_BLOCK_CHIME,   1.0F, SoundEvents.BEACON_ACTIVATE);
        theme("vampire",     ParticleTypes.SMOKE,           ParticleTypes.HEART,            SoundEvents.BAT_TAKEOFF,            0.8F, SoundEvents.WITHER_SPAWN);
        theme("wizard",      ParticleTypes.ENCHANT,         ParticleTypes.WITCH,            SoundEvents.EVOKER_CAST_SPELL,      1.0F, SoundEvents.EVOKER_PREPARE_SUMMON);
        theme("spider",      ParticleTypes.WHITE_ASH,       ParticleTypes.CRIT,             SoundEvents.SPIDER_AMBIENT,         1.0F, SoundEvents.SPIDER_HURT);
        theme("ninja",       ParticleTypes.LARGE_SMOKE,     ParticleTypes.SWEEP_ATTACK,     SoundEvents.PLAYER_ATTACK_SWEEP,    1.5F, SoundEvents.ENDERMAN_TELEPORT);
        theme("angel",       ParticleTypes.END_ROD,         ParticleTypes.GLOW,             SoundEvents.AMETHYST_BLOCK_CHIME,   1.5F, SoundEvents.BEACON_ACTIVATE);
        theme("enderman",    ParticleTypes.PORTAL,          ParticleTypes.REVERSE_PORTAL,   SoundEvents.ENDERMAN_TELEPORT,      1.0F, SoundEvents.ENDERMAN_SCREAM);
        theme("zombie",      ParticleTypes.SPORE_BLOSSOM_AIR, ParticleTypes.SMOKE,          SoundEvents.ZOMBIE_AMBIENT,         0.7F, SoundEvents.ZOMBIE_VILLAGER_CONVERTED);
        theme("jester",      ParticleTypes.NOTE,            ParticleTypes.FIREWORK,         SoundEvents.FIREWORK_ROCKET_TWINKLE, 1.0F, SoundEvents.FIREWORK_ROCKET_BLAST);
        theme("dragon",      ParticleTypes.WITCH,   ParticleTypes.FLAME,            SoundEvents.ENDER_DRAGON_FLAP,      0.9F, SoundEvents.ENDER_DRAGON_GROWL);
        theme("frost",       ParticleTypes.CLOUD,           ParticleTypes.SNOWFLAKE,        SoundEvents.GLASS_BREAK,            1.3F, SoundEvents.BEACON_DEACTIVATE);
        theme("stormcaller", ParticleTypes.ELECTRIC_SPARK,  ParticleTypes.CLOUD,            SoundEvents.LIGHTNING_BOLT_IMPACT,  1.2F, SoundEvents.LIGHTNING_BOLT_THUNDER);
        theme("necromancer", ParticleTypes.SOUL_FIRE_FLAME, ParticleTypes.SOUL,             SoundEvents.WITHER_SHOOT,           0.8F, SoundEvents.WITHER_SPAWN);
        theme("samurai",     ParticleTypes.SWEEP_ATTACK,    ParticleTypes.CRIT,             SoundEvents.PLAYER_ATTACK_CRIT,     1.0F, SoundEvents.LIGHTNING_BOLT_IMPACT);
        theme("shadow",      ParticleTypes.LARGE_SMOKE,     ParticleTypes.SQUID_INK,        SoundEvents.ENDERMAN_TELEPORT,      0.6F, SoundEvents.ELDER_GUARDIAN_CURSE);
        theme("gambler",     ParticleTypes.HAPPY_VILLAGER,  ParticleTypes.FIREWORK,         SoundEvents.EXPERIENCE_ORB_PICKUP,  1.0F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);
        theme("sandman",     ParticleTypes.POOF,            ParticleTypes.ASH,              SoundEvents.ENDER_DRAGON_FLAP,      1.2F, SoundEvents.RAVAGER_ROAR);
        theme("gravity",     ParticleTypes.REVERSE_PORTAL,  ParticleTypes.ENCHANT,          SoundEvents.ENDERMAN_TELEPORT,      0.5F, SoundEvents.END_PORTAL_SPAWN);
        theme("hunter",      ParticleTypes.CRIT,            ParticleTypes.ENCHANTED_HIT,    SoundEvents.ARROW_SHOOT,            1.0F, SoundEvents.RAVAGER_ROAR);
        theme("timelord",    ParticleTypes.REVERSE_PORTAL,  ParticleTypes.END_ROD,          SoundEvents.BEACON_DEACTIVATE,      1.5F, SoundEvents.BEACON_ACTIVATE);
        theme("gojo",        ParticleTypes.ELECTRIC_SPARK,  ParticleTypes.SOUL_FIRE_FLAME,  SoundEvents.ILLUSIONER_CAST_SPELL,  1.2F, SoundEvents.WARDEN_SONIC_BOOM);
        theme("yandere",     ParticleTypes.HEART,           ParticleTypes.CRIMSON_SPORE,    SoundEvents.VEX_CHARGE,             1.2F, SoundEvents.GHAST_SCREAM);
        theme("tsundere",    ParticleTypes.ANGRY_VILLAGER,  ParticleTypes.HEART,            SoundEvents.PLAYER_ATTACK_KNOCKBACK, 1.4F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);
        theme("sukuna",      ParticleTypes.SWEEP_ATTACK,    ParticleTypes.DAMAGE_INDICATOR, SoundEvents.PLAYER_ATTACK_SWEEP,    0.6F, SoundEvents.WITHER_SPAWN);
        theme("engineer",    ParticleTypes.CRIT,            ParticleTypes.ELECTRIC_SPARK,   SoundEvents.ANVIL_LAND,             1.4F, SoundEvents.BEACON_ACTIVATE);
        theme("saitama",     ParticleTypes.CRIT,            ParticleTypes.POOF,             SoundEvents.PLAYER_ATTACK_KNOCKBACK, 0.7F, SoundEvents.WARDEN_SONIC_BOOM);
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

    /** Epic rolls (id and percent chance). Rarer than rare, and never part of the normal pool. */
    private static final String[] EPIC_IDS = {"sukuna", "gojo", "yandere", "saitama"};
    private static final int[] EPIC_CHANCE = {1, 1, 1, 1};

    /** Rare rolls (id and percent chance). They are never part of the normal pool. */
    private static final String[] RARE_IDS = {"dragon", "timelord", "tsundere", "speedster"};
    private static final int[] RARE_CHANCE = {3, 2, 3, 3};

    private static boolean isEpic(String id) {
        for (String epic : EPIC_IDS) {
            if (epic.equals(id)) return true;
        }
        return false;
    }

    private static boolean isRare(String id) {
        for (String rare : RARE_IDS) {
            if (rare.equals(id)) return true;
        }
        return false;
    }

    private Power randomPower(String exceptId) {
        int roll = random.nextInt(100);
        int edge = 0;
        for (int i = 0; i < EPIC_IDS.length; i++) {
            edge += EPIC_CHANCE[i];
            if (roll >= edge) continue;
            Power epic = powers.get(EPIC_IDS[i]);
            if (epic != null && !EPIC_IDS[i].equals(exceptId)) return epic;
            return normalPower(exceptId);
        }
        for (int i = 0; i < RARE_IDS.length; i++) {
            edge += RARE_CHANCE[i];
            if (roll >= edge) continue;
            Power rare = powers.get(RARE_IDS[i]);
            if (rare != null && !RARE_IDS[i].equals(exceptId)) return rare;
            return normalPower(exceptId);
        }
        return normalPower(exceptId);
    }

    private Power normalPower(String exceptId) {
        List<Power> all = new ArrayList<>(powers.values());
        all.removeIf(p -> isRare(p.id()) || isEpic(p.id()));
        if (exceptId != null && all.size() > 1) all.removeIf(p -> p.id().equals(exceptId));
        return all.get(random.nextInt(all.size()));
    }

    private void announce(ServerPlayer player, Power power, boolean returning) {
        player.sendSystemMessage(Component.literal(
                "\u00a76\u00a7lYOUR POWER" + (returning ? "" : " (NEW)") + ": \u00a7r\u00a7e" + power.name()));
        player.sendSystemMessage(Component.literal("\u00a7a+ " + power.upside()));
        player.sendSystemMessage(Component.literal("\u00a7c- " + power.downside()));
        State lvl = states.get(player.getUUID());
        if (lvl != null) {
            player.sendSystemMessage(Component.literal("\u00a76* Level " + lvl.level + " \u00a77(" + lvl.xp + " xp"
                    + (lvl.level < LEVEL_XP.length ? ", next level at " + LEVEL_XP[lvl.level] : ", MAX LEVEL")
                    + "): +" + (lvl.level - 1) + " hearts, -" + (lvl.level - 1) * 10 + "% cooldowns"));
        }
        Body body = bodies.get(power.id());
        if (body != null) {
            player.sendSystemMessage(Component.literal("\u00a7b~ Body: " + body.text()));
        }
        String passive = passives.get(power.id());
        if (passive != null) {
            player.sendSystemMessage(Component.literal("\u00a7d* Passive: " + passive));
        }
        Ability ability = abilities.get(power.id());
        if (ability != null) {
            player.sendSystemMessage(Component.literal("\u00a7e! /ability (" + abilitySeconds(power.id(), ability)
                    + "s cooldown): " + ability.text()));
        }
        if (power.id().equals("gojo")) {
            player.sendSystemMessage(Component.literal("\u00a75!! /domain (10 min cooldown): Unlimited Void: "
                    + "for 10 seconds, everything within 16 blocks of where you cast it is frozen and trapped."));
        } else if (power.id().equals("sukuna")) {
            player.sendSystemMessage(Component.literal("\u00a75!! /domain does the same as /ultimate."));
        }
        Ultimate ultimate = ultimates.get(power.id());
        if (ultimate != null) {
            player.sendSystemMessage(Component.literal("\u00a7c!! /ultimate (" + ultimateSeconds(power.id(), ultimate) / 60
                    + " min cooldown): " + ultimate.text()));
        }
    }

    private static void apply(ServerPlayer player, Power power) {
        // ambient=true, visible=false: no particles or HUD clutter
        for (Holder<MobEffect> effect : power.buffs()) {
            player.addEffect(new MobEffectInstance(effect, 20 * 20, power.buffAmp(), true, false));
        }
        for (Holder<MobEffect> effect : power.debuffs()) {
            player.addEffect(new MobEffectInstance(effect, 20 * 20, power.debuffAmp(), true, false));
        }
    }

    private void clearEffects(ServerPlayer player, State state) {
        Power old = powers.get(state.powerId);
        if (old == null) return;
        if (old.id().equals("ghost") || old.id().equals("dragon")) revokeFlight(player);
        if (old.id().equals("timelord")) history.remove(player.getUUID());
        redNextUse.remove(player.getUUID());
        pendingEnd.remove(player.getUUID());
        turrets.remove(player.getUUID());
        domains.remove(player.getUUID());
        domainNextUse.remove(player.getUUID());
        burnoutUntil.remove(player.getUUID());
        if (old.id().equals("yandere")) {
            darlings.remove(player.getUUID());
            tetherNextUse.remove(player.getUUID());
        }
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
                if (parts.length >= 3) {
                    state.level = Math.max(1, Math.min(LEVEL_XP.length, Integer.parseInt(parts[1].trim())));
                    state.xp = Math.max(0, Integer.parseInt(parts[2].trim()));
                }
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
                    entry.getValue().powerId + "," + entry.getValue().level + "," + entry.getValue().xp);
        }
        // Write to a temporary file first, so a crash mid-save can't wipe everyone's powers.
        Path temp = saveFile.resolveSibling(saveFile.getFileName() + ".tmp");
        try {
            try (Writer writer = Files.newBufferedWriter(temp)) {
                props.store(writer, "Random Powers: player uuid = power id, level, xp");
            }
            Files.move(temp, saveFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[random_powers] Could not save " + saveFile + ": " + e);
        }
    }

    // -------------------------------------------------------------- passives

    private void passiveTick(ServerPlayer player, Power power) {
        if (!auraOff.contains(player.getUUID())) ambientFx(player, power);
        if (passivesOff.contains(player.getUUID())) {
            // Passives are switched off in /power ui: no tick bonuses (and Ghosts stop flying).
            if (power.id().equals("ghost")) revokeFlight(player);
            return;
        }
        switch (power.id()) {
            case "yandere" -> yanderePassive(player);
            case "engineer" -> {
                for (Turret t : turrets.getOrDefault(player.getUUID(), List.of())) {
                    if (t.level == player.level() && player.position().distanceToSqr(t.pos) <= 36.0) {
                        fx(player, MobEffects.RESISTANCE, 3, 1);
                        break;
                    }
                }
            }
            case "tsundere" -> {
                // Dere-dere: hurt players close to you get quietly healed.
                for (LivingEntity e : everyone(player, 8.0)) {
                    if (e instanceof ServerPlayer ally && ally.getHealth() < ally.getMaxHealth() / 2.0F) {
                        fx(ally, MobEffects.REGENERATION, 3, 0);
                        heartsAround(ally);
                        if (random.nextInt(6) == 0) {
                            ally.sendSystemMessage(Component.literal("\u00a7d" + player.getName().getString()
                                    + " \u00a77mutters: \u00a7o\"I-it's not like I'm healing you or anything, baka!\""));
                        }
                    }
                }
            }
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
            case "speedster" -> {
                if (player.isSprinting()) {
                    fx(player, MobEffects.SPEED, 3, 6);
                    fx(player, MobEffects.HASTE, 3, 3);
                    fx(player, MobEffects.JUMP_BOOST, 3, 1);
                    fx(player, MobEffects.RESISTANCE, 3, 0);
                }
            }
            case "cheetah" -> {
                if (player.isSprinting()) fx(player, MobEffects.SPEED, 3, 5);
            }
            case "kangaroo" -> {
                if (player.isSprinting()) fx(player, MobEffects.JUMP_BOOST, 3, 5);
            }
            case "tank" -> {
                if (player.getHealth() < player.getMaxHealth() / 2.0F) fx(player, MobEffects.RESISTANCE, 4, 1);
            }
            case "angel" -> {
                for (LivingEntity e : everyone(player, 6.0)) {
                    if (e instanceof ServerPlayer) fx(e, MobEffects.REGENERATION, 3, 0);
                }
            }
            case "jester" -> {
                if (random.nextInt(30) == 0) {
                    fx(player, goodEffects.get(random.nextInt(goodEffects.size())), 8, 1);
                }
            }
            case "dragon" -> {
                // In the End the Dragon is unstoppable.
                if (player.level().dimension() == Level.END) {
                    fx(player, MobEffects.REGENERATION, 4, 1);
                    fx(player, MobEffects.SPEED, 4, 1);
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
            case "frost" -> {
                // Cold Aura
                for (LivingEntity e : nearby(player, 4.0)) fx(e, MobEffects.SLOWNESS, 2, 0);
            }
            case "stormcaller" -> {
                if (player.level().isRaining()) {
                    fx(player, MobEffects.STRENGTH, 4, 1);
                    fx(player, MobEffects.SPEED, 4, 2);
                }
            }
            case "shadow" -> {
                // Stealth: sneak to vanish.
                if (player.isShiftKeyDown()) {
                    fx(player, MobEffects.INVISIBILITY, 3, 0);
                    fx(player, MobEffects.SPEED, 3, 1);
                }
            }
            case "gambler" -> {
                // High Roller: every so often fate hands you something good or bad.
                if (random.nextInt(25) == 0) {
                    if (random.nextBoolean()) {
                        fx(player, goodEffects.get(random.nextInt(goodEffects.size())), 8, 1);
                    } else {
                        List<Holder<MobEffect>> bad = List.of(MobEffects.SLOWNESS, MobEffects.WEAKNESS,
                                MobEffects.HUNGER, MobEffects.NAUSEA, MobEffects.MINING_FATIGUE);
                        fx(player, bad.get(random.nextInt(bad.size())), 5, 0);
                    }
                }
            }
            case "sandman" -> {
                // Water turns you to mud.
                if (player.isInWater()) {
                    fx(player, MobEffects.WEAKNESS, 3, 1);
                    fx(player, MobEffects.SLOWNESS, 3, 1);
                }
            }
            case "hunter" -> {
                // Tracker: everything nearby glows.
                for (LivingEntity e : nearby(player, 20.0)) fx(e, MobEffects.GLOWING, 2, 0);
            }
            case "bard" -> {
                // Catchy Tune: players close to you move a little faster.
                for (LivingEntity e : everyone(player, 6.0)) {
                    if (e instanceof ServerPlayer ally) fx(ally, MobEffects.SPEED, 3, 0);
                }
            }
            case "axolotl" -> {
                // Play Dead: when you're nearly dead you heal and harden.
                if (player.getHealth() <= 4.0F) {
                    fx(player, MobEffects.REGENERATION, 4, 1);
                    fx(player, MobEffects.RESISTANCE, 4, 0);
                }
            }
            default -> { }
        }
    }

    // -------------------------------------------------------------- dragon growth

    private static final int STAGE_TICKS = 30 * 60 * 20;
    private static final int TEEN_FLIGHT_TICKS = 2 * 60 * 20;
    private static final int BABY_FLIGHT_TICKS = 10 * 20;
    private static final int BABY_COOLDOWN_TICKS = 2 * 60 * 20;

    /** Per Dragon: {ticks played as Dragon, flight ticks used, baby flight cooldown ticks left}. */
    private final Map<UUID, int[]> dragons = new HashMap<>();

    private void tickDragons(MinecraftServer server) {
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            UUID id = p.getUUID();
            if (!powerIdOf(p).equals("dragon")) {
                dragons.remove(id); // a new Dragon always starts as a baby
                continue;
            }
            if (!p.isAlive()) continue;
            int[] d = dragons.computeIfAbsent(id, k -> new int[3]);
            int before = Math.min(2, d[0] / STAGE_TICKS);
            if (d[0] < 2 * STAGE_TICKS) d[0]++;
            int stage = Math.min(2, d[0] / STAGE_TICKS); // 0 baby, 1 teen, 2 adult

            if (stage > before) {
                d[1] = 0; // a fresh set of wings at each new stage
                d[2] = 0;
                p.sendSystemMessage(Component.literal(stage == 1
                        ? "\u00a7d\u00a7lYou grew into a TEEN dragon! You can fly for 2 minutes."
                        : "\u00a75\u00a7lYou are an ADULT dragon! You can fly freely."));
                sound((ServerLevel) p.level(), p.getX(), p.getY(), p.getZ(), SoundEvents.ENDER_DRAGON_GROWL, 1.5F, 1.0F);
                savePlayerData();
            }
            if (d[0] % 20 == 1 || stage > before) sizeDragon(p, stage);
            if (server.getTickCount() % 20 == 0 || stage > before) dragonEffects(p, stage);

            if (stage == 0) {
                // Baby: 10 seconds of flight, then a 2 minute cooldown.
                if (d[2] > 0) {
                    if (d[2] % 10 == 0) {
                        int left = (d[2] + 19) / 20;
                        p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket(
                                Component.literal(String.format("\u00a77Wings resting: %d:%02d", left / 60, left % 60))));
                    }
                    if (--d[2] == 0) {
                        d[1] = 0;
                        p.sendSystemMessage(Component.literal("\u00a7dYour little wings are rested!"));
                    }
                } else if (p.getAbilities().flying && !p.isCreative() && !p.isSpectator()) {
                    if (++d[1] >= BABY_FLIGHT_TICKS) d[2] = BABY_COOLDOWN_TICKS;
                    else if (d[1] % 10 == 1) {
                        p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket(
                                Component.literal("\u00a7dFlight: " + (BABY_FLIGHT_TICKS - d[1] + 19) / 20 + "s")));
                    }
                }
            }
            if (stage == 1) {
                if (p.getAbilities().flying && !p.isCreative() && !p.isSpectator()) d[1]++;
                else if (p.onGround() && d[1] > 0) d[1]--; // rest on the ground to recharge
            }
            boolean canFly = !passivesOff.contains(id)
                    && (stage == 2 || (stage == 0 && d[2] == 0) || (stage == 1 && d[1] < TEEN_FLIGHT_TICKS
                    // after running out, rest until there are 10 seconds of flight again
                    && (p.getAbilities().mayfly || d[1] <= TEEN_FLIGHT_TICKS - 200)));
            if (canFly) grantFlight(p);
            else if (p.getAbilities().mayfly) revokeFlight(p);

            if (stage == 1 && p.getAbilities().flying && d[0] % 10 == 0) {
                int left = (TEEN_FLIGHT_TICKS - d[1]) / 20;
                p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket(
                        Component.literal((left <= 10 ? "\u00a7cLAND NOW! " : "\u00a7d") + "Flight: " + left + "s")));
            }
        }
    }

    /** Lines for the power icon in /power ui. */
    private void addDragonInfo(UUID id, List<Component> info) {
        int[] d = dragons.getOrDefault(id, new int[3]);
        int stage = Math.min(2, d[0] / STAGE_TICKS);
        if (stage == 2) {
            info.add(loreLine("\u00a75Stage: Adult (fully grown)"));
            return;
        }
        if (stage == 0) {
            int rest = (d[2] + 19) / 20;
            info.add(loreLine(d[2] > 0 ? String.format("\u00a7cFlight back in %d:%02d", rest / 60, rest % 60)
                    : "\u00a7aFlight ready: " + (BABY_FLIGHT_TICKS - d[1] + 19) / 20 + "s"));
        }
        int seconds = ((stage + 1) * STAGE_TICKS - d[0] + 19) / 20;
        info.add(loreLine("\u00a7dStage: " + (stage == 0 ? "Baby" : "Teen")));
        info.add(loreLine("\u00a7d" + (stage == 0 ? "Teen" : "Adult") + " in " + seconds / 60 + "m " + seconds % 60 + "s"));
    }

    private int dragonStage(ServerPlayer p) {
        int[] d = dragons.get(p.getUUID());
        return d == null ? 0 : Math.min(2, d[0] / STAGE_TICKS);
    }

    /** Short effects, refreshed every second, so they end soon after the power is lost. */
    private void dragonEffects(ServerPlayer p, int stage) {
        if (stage == 0) {
            fx(p, MobEffects.SPEED, 3, 0);
        } else {
            fx(p, MobEffects.STRENGTH, 3, stage - 1);
            fx(p, MobEffects.RESISTANCE, 3, stage - 1);
            fx(p, MobEffects.SPEED, 3, stage - 1);
        }
        if (stage == 2) {
            fx(p, MobEffects.REGENERATION, 3, 0);
        } else {
            fx(p, MobEffects.HUNGER, 3, 0);
            fx(p, MobEffects.MINING_FATIGUE, 3, 0);
        }
    }

    private void sizeDragon(ServerPlayer p, int stage) {
        double[] scale = {-0.5, -0.1, 0.6};
        double[] health = {0, 10, 20};
        double[] attack = {1, 2, 4};
        setDragonStat(p, "scale", Attributes.SCALE, MULT, scale[stage]);
        setDragonStat(p, "health", Attributes.MAX_HEALTH, ADD, health[stage]);
        setDragonStat(p, "attack", Attributes.ATTACK_DAMAGE, ADD, attack[stage]);
        if (p.getHealth() > p.getMaxHealth()) p.setHealth(p.getMaxHealth());
    }

    private void setDragonStat(ServerPlayer p, String key, Holder<Attribute> attribute,
                               AttributeModifier.Operation op, double amount) {
        AttributeInstance inst = p.getAttribute(attribute);
        if (inst == null) return;
        Mod m = mod(key, attribute, op, amount);
        inst.addOrUpdateTransientModifier(new AttributeModifier(m.id(), m.amount(), m.op()));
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

    private List<LivingEntity> nearby(ServerPlayer player, double radius) {
        List<LivingEntity> result = everyone(player, radius);
        result.removeIf(e -> isFriend(player, e));
        return result;
    }

    /** Everything around the player, friends included. Used by healing effects. */
    private static List<LivingEntity> everyone(ServerPlayer player, double radius) {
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

    private ItemStack randomLoot() {
        ItemStack[] loot = {
                new ItemStack(Items.DIAMOND, 1), new ItemStack(Items.EMERALD, 3),
                new ItemStack(Items.GOLDEN_APPLE, 1), new ItemStack(Items.GOLD_INGOT, 4),
                new ItemStack(Items.IRON_INGOT, 6), new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.EXPERIENCE_BOTTLE, 5) };
        return loot[random.nextInt(loot.length)];
    }

    private void ultimate(String powerId, String text, int cooldownSeconds, Action action) {
        ultimates.put(powerId, new Ultimate(text, cooldownSeconds, withFx(powerId, true, action)));
    }

    private static List<ServerPlayer> playersNear(ServerPlayer p, MinecraftServer server, double radius) {
        List<ServerPlayer> result = new ArrayList<>();
        for (ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other.level() == p.level() && other.distanceToSqr(p) <= radius * radius) result.add(other);
        }
        return result;
    }

    private void ability(String powerId, String text, int cooldownSeconds, Action action) {
        abilities.put(powerId, new Ability(text, cooldownSeconds, withFx(powerId, false, action)));
    }

    private void registerAbilities() {
        ability("speedster", "Overdrive: Speed X, Haste V, Strength II, Resistance II and Jump Boost II for 12 seconds.", 20, (p, server) -> {
            fx(p, MobEffects.SPEED, 12, 9);
            fx(p, MobEffects.HASTE, 12, 4);
            fx(p, MobEffects.STRENGTH, 12, 1);
            fx(p, MobEffects.RESISTANCE, 12, 1);
            fx(p, MobEffects.JUMP_BOOST, 12, 1);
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

        ability("fire_walker", "Flame Burst: sets everything within 6 blocks on fire. The ground within 6 blocks catches fire.", 30, (p, server) -> {
            igniteGround((ServerLevel) p.level(), p.position(), 6.0, 30);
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
                fx(e, MobEffects.WEAKNESS, 6, 0);
                fx(e, MobEffects.SLOWNESS, 6, 1);
            }
            fx(p, MobEffects.SPEED, 6, 3);
        });

        ability("lucky_charm", "Jackpot: get two random loot items.", 40, (p, server) -> {
            giveItem(p, randomLoot());
            giveItem(p, randomLoot());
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

        ability("plant", "Bloom: Regeneration IV and Saturation for 10 seconds. Dirt within 8 blocks turns to grass and flowers bloom.", 30, (p, server) -> {
            growArea((ServerLevel) p.level(), p.position(), 8.0);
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

        ability("merchant", "Pay Day: get 2 to 5 emeralds.", 60, (p, server) ->
                giveItem(p, new ItemStack(Items.EMERALD, 2 + random.nextInt(4))));

        ability("monk", "Inner Peace: heals you by 4 hearts and gives Regeneration II for 10 seconds.", 30, (p, server) -> {
            p.heal(8.0F);
            fx(p, MobEffects.REGENERATION, 10, 1);
        });

        ability("vampire", "Life Drain: weakens and slows everything within 8 blocks and heals you 2 hearts for each one (up to 8).", 30, (p, server) -> {
            int count = 0;
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.WEAKNESS, 6, 0);
                fx(e, MobEffects.SLOWNESS, 6, 0);
                count++;
            }
            p.heal(Math.min(16.0F, 4.0F * count));
            if (count == 0) p.sendSystemMessage(Component.literal("\u00a77Nobody close enough to drain."));
        });

        ability("wizard", "Arcane Blast: everything within 8 blocks floats up and glows for a few seconds, and you get Absorption.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.LEVITATION, 3, 0);
                fx(e, MobEffects.GLOWING, 8, 0);
            }
            fx(p, MobEffects.ABSORPTION, 8, 1);
        });

        ability("spider", "Web Trap: everything within 8 blocks is Slowed (V) and Weakened for 6 seconds.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.SLOWNESS, 6, 4);
                fx(e, MobEffects.WEAKNESS, 6, 0);
            }
        });

        ability("ninja", "Smoke Bomb: everything within 8 blocks goes Blind for 4 seconds, and you turn invisible with Speed IV for 8 seconds.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 8.0)) fx(e, MobEffects.BLINDNESS, 4, 0);
            fx(p, MobEffects.INVISIBILITY, 8, 0);
            fx(p, MobEffects.SPEED, 8, 3);
        });

        ability("angel", "Blessing: every player within 15 blocks gets Regeneration III, Absorption II and Resistance for 10 seconds.", 30, (p, server) -> {
            for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                if (other.level() != p.level() || other.distanceToSqr(p) > 15.0 * 15.0) continue;
                fx(other, MobEffects.REGENERATION, 10, 2);
                fx(other, MobEffects.ABSORPTION, 10, 1);
                fx(other, MobEffects.RESISTANCE, 10, 0);
                if (other != p) {
                    other.sendSystemMessage(Component.literal(
                            "\u00a7f" + p.getName().getString() + " \u00a7eblessed you!"));
                }
            }
        });

        ability("enderman", "Blink: teleport up to 14 blocks in the direction you are looking.", 15, (p, server) -> blink(p));

        ability("zombie", "Rotting Roar: everything within 8 blocks gets Hunger III, Weakness and Nausea, and you get Strength II.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.HUNGER, 8, 2);
                fx(e, MobEffects.WEAKNESS, 8, 0);
                fx(e, MobEffects.NAUSEA, 5, 0);
            }
            fx(p, MobEffects.STRENGTH, 8, 1);
        });

        ability("jester", "Wild Card: four random good effects for 25 seconds.", 30, (p, server) -> {
            List<Holder<MobEffect>> pool = new ArrayList<>(List.of(
                    MobEffects.SPEED, MobEffects.STRENGTH, MobEffects.JUMP_BOOST, MobEffects.RESISTANCE,
                    MobEffects.REGENERATION, MobEffects.HASTE, MobEffects.FIRE_RESISTANCE,
                    MobEffects.ABSORPTION, MobEffects.NIGHT_VISION));
            Collections.shuffle(pool, random);
            for (int i = 0; i < 4; i++) fx(p, pool.get(i), 25, 1);
            p.sendSystemMessage(Component.literal("\u00a7dWild Card! \u00a77Four random effects!"));
        });

        ability("dragon", "Dragon's Breath: burns, Weakens and Slows everything nearby and gives you Strength. Bigger, longer and stronger each time you grow. Teens and adults also set the ground on fire.", 40, (p, server) -> {
            int stage = dragonStage(p);
            double radius = new double[] {4.0, 7.0, 11.0}[stage];
            int seconds = new int[] {4, 7, 10}[stage];
            if (stage > 0) igniteGround((ServerLevel) p.level(), p.position(), radius, 30);
            for (LivingEntity e : nearby(p, radius)) {
                e.igniteForSeconds(seconds);
                fx(e, MobEffects.WEAKNESS, seconds, stage == 2 ? 1 : 0);
                fx(e, MobEffects.SLOWNESS, seconds, stage == 2 ? 1 : 0);
            }
            fx(p, MobEffects.STRENGTH, seconds, stage + 1);
        });
    }

    // ------------------------------------------------------- new powers (v2)

    /** Timelord: remembers where you were each second (last 10 seconds). */
    private void recordHistory(ServerPlayer p) {
        if (!p.isAlive()) return;
        Deque<Snapshot> q = history.computeIfAbsent(p.getUUID(), k -> new ArrayDeque<>());
        q.addLast(new Snapshot((ServerLevel) p.level(), p.getX(), p.getY(), p.getZ(), p.getHealth()));
        while (q.size() > 11) q.removeFirst();
    }

    /** Timelord: jump back in time by roughly this many seconds. Returns false if there is no past yet. */
    private boolean rewind(ServerPlayer p, int secondsBack) {
        Deque<Snapshot> q = history.get(p.getUUID());
        if (q == null || q.isEmpty()) return false;
        List<Snapshot> list = new ArrayList<>(q);
        Snapshot s = list.get(Math.max(0, list.size() - 1 - secondsBack));
        p.teleportTo(s.level(), s.x(), s.y(), s.z(), Set.of(), p.getYRot(), p.getXRot(), true);
        if (s.health() > p.getHealth()) p.setHealth(Math.min(s.health(), p.getMaxHealth()));
        fx(p, MobEffects.SLOW_FALLING, 3, 0);
        return true;
    }

    // ============================================================ SETTINGS

    private final Properties settings = new Properties();

    private int abilitySeconds(String id, Ability ability) {
        double base = setting("cooldown.ability." + id, ability.cooldownSeconds(), 1, 3600);
        return (int) Math.round(base * setting("ability_cooldown_multiplier", 1.0, 0.1, 10));
    }

    private int ultimateSeconds(String id, Ultimate ultimate) {
        double base = setting("cooldown.ultimate." + id, ultimate.cooldownSeconds(), 5, 7200);
        return (int) Math.round(base * setting("ultimate_cooldown_multiplier", 1.0, 0.1, 10));
    }

    /** A number from the settings file, kept between min and max. Bad or missing values use the default. */
    private double setting(String key, double fallback, double min, double max) {
        String text = settings.getProperty(key);
        if (text == null) return fallback;
        try {
            double value = Double.parseDouble(text.trim());
            return Double.isNaN(value) ? fallback : Math.max(min, Math.min(max, value));
        } catch (NumberFormatException e) {
            System.err.println("[random_powers] Not a number for " + key + ": " + text);
            return fallback;
        }
    }

    private void loadSettings() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("random_powers_settings.properties");
        if (!Files.exists(file)) writeDefaultSettings(file);
        settings.clear();
        try (Reader reader = Files.newBufferedReader(file)) {
            settings.load(reader);
        } catch (IOException e) {
            System.err.println("[random_powers] Could not read " + file + ": " + e);
        }
        TURRET_DAMAGE = (float) setting("turret_damage", 4.0, 0, 20);
        TURRET_RANGE = setting("turret_range", 12.0, 1, 32);
        WORLD_EFFECTS = !"false".equalsIgnoreCase(settings.getProperty("world_effects", "true").trim());
        for (int i = 0; i < EPIC_IDS.length; i++) {
            EPIC_CHANCE[i] = (int) setting("chance." + EPIC_IDS[i], 1, 0, 100);
        }
        int[] rareDefaults = {3, 2, 3, 3};
        for (int i = 0; i < RARE_IDS.length; i++) {
            RARE_CHANCE[i] = (int) setting("chance." + RARE_IDS[i], rareDefaults[i], 0, 100);
        }
    }

    private void writeDefaultSettings(Path file) {
        List<String> lines = new ArrayList<>();
        lines.add("# Random Powers settings. After editing, run /power reload.");
        lines.add("# Multipliers: 2.0 doubles every cooldown, 0.5 halves it.");
        lines.add("ability_cooldown_multiplier=1.0");
        lines.add("ultimate_cooldown_multiplier=1.0");
        lines.add("# Turret damage is in health points (2 = one heart).");
        lines.add("turret_damage=4.0");
        lines.add("turret_range=12.0");
        lines.add("# false turns off block-changing effects such as freezing and lightning.");
        lines.add("world_effects=true");
        lines.add("# Percent chance to roll each rare or epic power.");
        for (String id : EPIC_IDS) lines.add("chance." + id + "=1");
        int[] rareDefaults = {3, 2, 3, 3};
        for (int i = 0; i < RARE_IDS.length; i++) lines.add("chance." + RARE_IDS[i] + "=" + rareDefaults[i]);
        lines.add("# Cooldowns in seconds for each power.");
        for (String id : powers.keySet()) {
            Ability ability = abilities.get(id);
            if (ability != null) lines.add("cooldown.ability." + id + "=" + ability.cooldownSeconds());
            Ultimate ultimate = ultimates.get(id);
            if (ultimate != null) lines.add("cooldown.ultimate." + id + "=" + ultimate.cooldownSeconds());
        }
        try {
            Files.write(file, lines);
        } catch (IOException e) {
            System.err.println("[random_powers] Could not write " + file + ": " + e);
        }
    }

    // ============================================================ FRIENDS AND STATS

    private static final class Stats {
        int kills;
        int deaths;
        int abilities;
        int ultimates;
    }

    /** Owner -> players the owner's area attacks and turrets leave alone. */
    private final Map<UUID, Set<UUID>> trusted = new HashMap<>();
    private final Map<UUID, Stats> stats = new HashMap<>();
    /** /power ui settings (saved per player). A player in a set has that thing turned OFF. */
    private final Set<UUID> passivesOff = new HashSet<>();
    private final Set<UUID> auraOff = new HashSet<>();
    private final Set<UUID> soundsOff = new HashSet<>();
    /** Cosmetic particle trail each player picked in /power ui (uuid -> trail id). */
    private final Map<UUID, String> trails = new HashMap<>();
    /** UI clicks run on the next tick, so a menu is never closed from inside its own click. */
    private final List<Runnable> uiLater = new ArrayList<>();
    private boolean playersDirty = false;

    private boolean isFriend(ServerPlayer owner, LivingEntity other) {
        return owner != null && other instanceof ServerPlayer
                && trusted.getOrDefault(owner.getUUID(), Set.of()).contains(other.getUUID());
    }

    private Stats statsOf(UUID id) {
        return stats.computeIfAbsent(id, k -> new Stats());
    }

    private void registerStats() {
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayer victim) {
                statsOf(victim.getUUID()).deaths++;
                playersDirty = true;
            }
            if (source.getEntity() instanceof ServerPlayer killer && killer != entity) {
                statsOf(killer.getUUID()).kills++;
                playersDirty = true;
            }
        });
    }

    private int showStats(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        Stats mine = statsOf(ctx.getSource().getPlayerOrException().getUUID());
        String text = "\u00a76Your stats:\n\u00a77Kills: \u00a7e" + mine.kills
                + "\n\u00a77Deaths: \u00a7e" + mine.deaths
                + "\n\u00a77Abilities used: \u00a7e" + mine.abilities
                + "\n\u00a77Ultimates used: \u00a7e" + mine.ultimates;
        ctx.getSource().sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private int setTrust(CommandContext<CommandSourceStack> ctx, ServerPlayer friend, boolean add)
            throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        if (p == friend) {
            ctx.getSource().sendFailure(Component.literal("Your own attacks already skip you."));
            return 0;
        }
        Set<UUID> mine = trusted.computeIfAbsent(p.getUUID(), k -> new HashSet<>());
        if (add) mine.add(friend.getUUID());
        else mine.remove(friend.getUUID());
        playersDirty = true;
        String name = friend.getName().getString();
        ctx.getSource().sendSuccess(() -> Component.literal(add
                ? "Your area attacks and turrets will now skip " + name + "."
                : "You no longer trust " + name + "."), false);
        return 1;
    }

    private int showTrusted(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        Set<UUID> mine = trusted.getOrDefault(p.getUUID(), Set.of());
        List<String> names = new ArrayList<>();
        for (UUID id : mine) {
            ServerPlayer friend = ctx.getSource().getServer().getPlayerList().getPlayer(id);
            names.add(friend == null ? "(offline player)" : friend.getName().getString());
        }
        String text = names.isEmpty() ? "You haven't trusted anyone yet." : "You trust: " + String.join(", ", names);
        ctx.getSource().sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private Path playerDataFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("random_powers_players.properties");
    }

    private void loadPlayerData() {
        Path file = playerDataFile();
        if (!Files.exists(file)) return;
        Properties props = new Properties();
        try (Reader reader = Files.newBufferedReader(file)) {
            props.load(reader);
        } catch (IOException e) {
            System.err.println("[random_powers] Could not read " + file + ": " + e);
            return;
        }
        for (String key : props.stringPropertyNames()) {
            try {
                String value = props.getProperty(key);
                if (key.startsWith("trust.")) {
                    Set<UUID> friends = new HashSet<>();
                    for (String part : value.split(",")) {
                        if (!part.isBlank()) friends.add(UUID.fromString(part.trim()));
                    }
                    trusted.put(UUID.fromString(key.substring(6)), friends);
                } else if (key.startsWith("stats.")) {
                    String[] parts = value.split(",");
                    if (parts.length < 4) continue;
                    Stats loaded = statsOf(UUID.fromString(key.substring(6)));
                    loaded.kills = Integer.parseInt(parts[0]);
                    loaded.deaths = Integer.parseInt(parts[1]);
                    loaded.abilities = Integer.parseInt(parts[2]);
                    loaded.ultimates = Integer.parseInt(parts[3]);
                } else if (key.startsWith("dragon.")) {
                    String[] parts = value.split(",");
                    if (parts.length < 2) continue;
                    dragons.put(UUID.fromString(key.substring(7)),
                            new int[] {Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                                    parts.length > 2 ? Integer.parseInt(parts[2]) : 0});
                } else if (key.startsWith("ui.")) {
                    String[] parts = value.split(",");
                    if (parts.length < 4) continue;
                    UUID who = UUID.fromString(key.substring(3));
                    if (parts[0].equals("1")) passivesOff.add(who);
                    if (parts[1].equals("1")) auraOff.add(who);
                    if (parts[2].equals("1")) soundsOff.add(who);
                    if (trailParticle(parts[3]) != null) trails.put(who, parts[3]);
                }
            } catch (IllegalArgumentException e) {
                System.err.println("[random_powers] Skipping bad player entry: " + key);
            }
        }
    }

    private void savePlayerData() {
        Properties props = new Properties();
        trusted.forEach((owner, friends) -> {
            List<String> ids = new ArrayList<>();
            for (UUID friend : friends) ids.add(friend.toString());
            props.setProperty("trust." + owner, String.join(",", ids));
        });
        stats.forEach((id, st) -> props.setProperty("stats." + id,
                st.kills + "," + st.deaths + "," + st.abilities + "," + st.ultimates));
        dragons.forEach((id, d) -> props.setProperty("dragon." + id, d[0] + "," + d[1] + "," + d[2]));
        Set<UUID> uiPlayers = new HashSet<>(passivesOff);
        uiPlayers.addAll(auraOff);
        uiPlayers.addAll(soundsOff);
        uiPlayers.addAll(trails.keySet());
        for (UUID who : uiPlayers) {
            props.setProperty("ui." + who, (passivesOff.contains(who) ? "1" : "0") + ","
                    + (auraOff.contains(who) ? "1" : "0") + "," + (soundsOff.contains(who) ? "1" : "0")
                    + "," + trails.getOrDefault(who, "none"));
        }
        Path file = playerDataFile();
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            try (Writer writer = Files.newBufferedWriter(temp)) {
                props.store(writer, "Random Powers: friends and stats");
            }
            Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            System.err.println("[random_powers] Could not save " + file + ": " + e);
        }
    }

    // ============================================================ COOLDOWN DISPLAY

    /** Shows running cooldowns above the hotbar. Nothing is shown when everything is ready. */
    private void showTimers(ServerPlayer p) {
        List<String> parts = new ArrayList<>();
        addTimer(parts, "\u00a7eAbility ", nextUse.get(p.getUUID()));
        addTimer(parts, "\u00a74Red ", redNextUse.get(p.getUUID()));
        addTimer(parts, "\u00a7cUltimate ", ultNextUse.get(p.getUUID()));
        if (parts.isEmpty()) return;
        p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket(
                Component.literal(String.join(" \u00a78| ", parts))));
    }

    private static void addTimer(List<String> parts, String label, Long readyAt) {
        if (readyAt != null && readyAt > System.currentTimeMillis()) parts.add(label + timeLeft(readyAt));
    }

    // ============================================================ POWER MENU

    private static final int MENU_SIZE = 54;

    /** A chest screen where nothing can be taken. Clicking an icon reports its slot instead. */
    private static final class PowerMenu extends net.minecraft.world.inventory.ChestMenu {
        private long lastClick = 0L;

        PowerMenu(int containerId, net.minecraft.world.entity.player.Inventory inventory,
                  net.minecraft.world.SimpleContainer icons, IntConsumer onClick) {
            super(net.minecraft.world.inventory.MenuType.GENERIC_9x6, containerId, inventory, icons, 6);
            for (int i = 0; i < MENU_SIZE; i++) {
                final int index = i;
                net.minecraft.world.inventory.Slot old = slots.get(i);
                net.minecraft.world.inventory.Slot locked = new net.minecraft.world.inventory.Slot(
                        old.container, old.getContainerSlot(), old.x, old.y) {
                    @Override
                    public boolean mayPlace(ItemStack stack) {
                        return false;
                    }

                    @Override
                    public boolean mayPickup(net.minecraft.world.entity.player.Player player) {
                        long now = System.currentTimeMillis();
                        if (now - lastClick > 300) {
                            lastClick = now;
                            onClick.accept(index);
                        }
                        return false;
                    }
                };
                locked.index = i;
                slots.set(i, locked);
            }
        }

        @Override
        public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player player, int slot) {
            return ItemStack.EMPTY;
        }
    }

    private int openPowerMenu(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        openPowerList(ctx.getSource().getPlayerOrException());
        return 1;
    }

    private void openPowerList(ServerPlayer p) {
        List<Power> shown = new ArrayList<>(powers.values());
        net.minecraft.world.SimpleContainer icons = new net.minecraft.world.SimpleContainer(MENU_SIZE);
        for (int i = 0; i < Math.min(MENU_SIZE, shown.size()); i++) {
            Power power = shown.get(i);
            ItemStack icon = new ItemStack(isEpic(power.id()) ? Items.NETHER_STAR
                    : isRare(power.id()) ? Items.DIAMOND : Items.PAPER);
            icon.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                    Component.literal("\u00a7e" + power.name()));
            icons.setItem(i, icon);
        }
        p.openMenu(new net.minecraft.world.SimpleMenuProvider(
                (containerId, inventory, player) -> new PowerMenu(containerId, inventory, icons, slot -> {
                    if (slot < shown.size()) describePower(p, shown.get(slot));
                }),
                Component.literal("Powers: click one to read about it")));
    }

    // ============================================================ SPEEDSTER: time stop and time travel

    private static final int TIME_STOP_TICKS = 8 * 20;
    private static final int PAST_SECONDS = 180;
    private static final int RUN_TICKS = 5 * 20;

    private UUID timeStopper = null;
    private int timeStopLeft = 0;
    private final Map<UUID, Snapshot> heldPlayers = new HashMap<>();
    private final Map<UUID, Deque<Snapshot>> speedPast = new HashMap<>();
    private final Map<UUID, Integer> speedRun = new HashMap<>();
    private final Map<UUID, Long> timeTravelReady = new HashMap<>();
    private int pastClock = 0;

    private boolean heldByTimeStop(ServerPlayer p) {
        return timeStopper != null && !timeStopper.equals(p.getUUID());
    }

    private void startTimeStop(ServerPlayer p, MinecraftServer server) {
        // If an operator already used /tick freeze, leave it alone.
        if (server.tickRateManager().isFrozen()) return;
        timeStopper = p.getUUID();
        timeStopLeft = TIME_STOP_TICKS;
        heldPlayers.clear();
        server.tickRateManager().setFrozen(true);
        ServerLevel level = (ServerLevel) p.level();
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.BEACON_DEACTIVATE, 2.0F, 0.5F);
        burst(level, ParticleTypes.END_ROD, p.getX(), p.getY() + 1.0, p.getZ(), 120, 0.3, 0.6);
    }

    private void endTimeStop(MinecraftServer server) {
        if (timeStopper == null) return;
        ServerPlayer flash = server.getPlayerList().getPlayer(timeStopper);
        if (flash != null) {
            sound((ServerLevel) flash.level(), flash.getX(), flash.getY(), flash.getZ(), SoundEvents.BEACON_ACTIVATE, 2.0F, 1.6F);
        }
        timeStopper = null;
        heldPlayers.clear();
        server.tickRateManager().setFrozen(false);
    }

    private void tickSpeedsters(MinecraftServer server) {
        tickCutscenes(server);
        if (timeStopper != null) {
            ServerPlayer flash = server.getPlayerList().getPlayer(timeStopper);
            if (flash == null || !flash.isAlive() || !powerIdOf(flash).equals("speedster") || --timeStopLeft <= 0) {
                endTimeStop(server);
            } else {
                // The vanilla freeze doesn't stop players, so hold them in place.
                for (ServerPlayer other : server.getPlayerList().getPlayers()) {
                    if (other == flash || !other.isAlive() || other.isSpectator()) continue;
                    Snapshot s = heldPlayers.computeIfAbsent(other.getUUID(), k -> new Snapshot(
                            (ServerLevel) other.level(), other.getX(), other.getY(), other.getZ(), other.getHealth()));
                    other.teleportTo(s.level(), s.x(), s.y(), s.z(), Set.of(), other.getYRot(), other.getXRot(), true);
                    other.setDeltaMovement(Vec3.ZERO);
                }
            }
        }

        boolean secondPassed = ++pastClock >= 20;
        if (secondPassed) pastClock = 0;
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            UUID id = p.getUUID();
            if (cutscenes.containsKey(id)) continue;
            wallRun(p);
            if (!powerIdOf(p).equals("speedster")) {
                speedPast.remove(id);
                speedRun.remove(id);
                continue;
            }
            if (!p.isAlive() || p.isSpectator()) {
                speedRun.remove(id);
                continue;
            }
            Deque<Snapshot> past = speedPast.computeIfAbsent(id, k -> new ArrayDeque<>());
            if (secondPassed) {
                past.addLast(new Snapshot((ServerLevel) p.level(), p.getX(), p.getY(), p.getZ(), p.getHealth()));
                while (past.size() > PAST_SECONDS) past.removeFirst();
            }

            MobEffectInstance speed = p.getEffect(MobEffects.SPEED);
            boolean fastEnough = speed != null && speed.getAmplifier() >= 9 && p.isSprinting()
                    && timeStopper == null && !passivesOff.contains(id)
                    && System.currentTimeMillis() >= timeTravelReady.getOrDefault(id, 0L);
            if (!fastEnough) {
                // A small bump shouldn't restart the whole run: lose progress slowly instead.
                speedRun.computeIfPresent(id, (k, v) -> v > 3 && speed != null ? v - 3 : null);
                continue;
            }
            int ran = speedRun.merge(id, 1, Integer::sum);
            ServerLevel level = (ServerLevel) p.level();
            level.sendParticles(ParticleTypes.ELECTRIC_SPARK, p.getX(), p.getY() + 1.0, p.getZ(), 8, 0.4, 0.6, 0.4, 0.1);
            if (past.isEmpty()) continue; // less than a second of past so far
            if (ran % 20 == 1 && ran < RUN_TICKS) {
                p.sendSystemMessage(Component.literal("\u00a7eTime is bending... \u00a76" + (RUN_TICKS - ran + 19) / 20));
            }
            if (ran >= RUN_TICKS) startCutscene(p);
        }
    }

    // ---- wall running

    private final Map<UUID, Integer> sprintMemory = new HashMap<>();
    private final Set<UUID> onWall = new java.util.HashSet<>();

    /** Sprint into a wall while looking level or up to run up it. Sneak or look down to let go (you fall normally). */
    private void wallRun(ServerPlayer p) {
        UUID id = p.getUUID();
        // The game stops your sprint when you hit a wall, so remember it for half a second.
        if (p.isSprinting()) sprintMemory.put(id, 10);
        else sprintMemory.computeIfPresent(id, (k, t) -> t > 1 ? t - 1 : null);

        boolean climbing = powerIdOf(p).equals("speedster") && !passivesOff.contains(id)
                && p.isAlive() && !p.isSpectator() && !p.isShiftKeyDown() && !heldByTimeStop(p)
                && (onWall.contains(id) || sprintMemory.containsKey(id))
                && p.getXRot() < 20 && facingWall(p);
        if (climbing) {
            onWall.add(id);
            p.addEffect(new MobEffectInstance(MobEffects.LEVITATION, 6, 9, false, false));
            ((ServerLevel) p.level()).sendParticles(ParticleTypes.ELECTRIC_SPARK,
                    p.getX(), p.getY(), p.getZ(), 6, 0.2, 0.3, 0.2, 0.1);
        } else if (onWall.remove(id)) {
            p.removeEffect(MobEffects.LEVITATION);
            if (!p.isShiftKeyDown() && p.getXRot() < 20 && !facingWall(p)) {
                // Reached the top: hop forward onto the ledge.
                double yaw = Math.toRadians(p.getYRot());
                p.setDeltaMovement(-Math.sin(yaw) * 0.45, 0.35, Math.cos(yaw) * 0.45);
                p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket(p));
            }
        }
    }

    private boolean facingWall(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        double yaw = Math.toRadians(p.getYRot());
        double x = p.getX() - Math.sin(yaw) * 0.7;
        double z = p.getZ() + Math.cos(yaw) * 0.7;
        for (double up : new double[] {0.2, 1.2}) {
            BlockPos bp = BlockPos.containing(x, p.getY() + up, z);
            if (!level.getBlockState(bp).getCollisionShape(level, bp).isEmpty()) return true;
        }
        return false;
    }

    // ---- time travel cutscene

    private static final int CUTSCENE_TICKS = 100;

    private static final class Cutscene {
        net.minecraft.world.entity.decoration.ArmorStand ghost;
        net.minecraft.world.entity.decoration.ArmorStand camera;
        Vec3 center;
        int age;
    }

    private final Map<UUID, Cutscene> cutscenes = new HashMap<>();

    private int forceRewind(ServerPlayer p) {
        if (cutscenes.containsKey(p.getUUID())) return 0;
        Deque<Snapshot> past = speedPast.get(p.getUUID());
        if (!powerIdOf(p).equals("speedster") || past == null || past.isEmpty()) {
            p.sendSystemMessage(Component.literal("\u00a7cYou need to be the Speedster (for at least a second) to do that."));
            return 0;
        }
        startCutscene(p);
        return 1;
    }

    private void startCutscene(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        Cutscene c = new Cutscene();
        c.center = p.position();
        c.ghost = new net.minecraft.world.entity.decoration.ArmorStand(level, p.getX(), p.getY(), p.getZ());
        c.ghost.setNoGravity(true);
        c.ghost.setShowArms(true);
        ItemStack head = new ItemStack(net.minecraft.world.item.Items.PLAYER_HEAD);
        head.set(net.minecraft.core.component.DataComponents.PROFILE,
                net.minecraft.world.item.component.ResolvableProfile.createResolved(p.getGameProfile()));
        c.ghost.setItemSlot(EquipmentSlot.HEAD, head);
        c.ghost.setItemSlot(EquipmentSlot.CHEST, redLeather(net.minecraft.world.item.Items.LEATHER_CHESTPLATE));
        c.ghost.setItemSlot(EquipmentSlot.LEGS, redLeather(net.minecraft.world.item.Items.LEATHER_LEGGINGS));
        c.ghost.setItemSlot(EquipmentSlot.FEET, redLeather(net.minecraft.world.item.Items.LEATHER_BOOTS));
        c.camera = new net.minecraft.world.entity.decoration.ArmorStand(level, p.getX(), p.getY() + 3, p.getZ());
        c.camera.setNoGravity(true);
        c.camera.setInvisible(true);
        level.addFreshEntity(c.ghost);
        level.addFreshEntity(c.camera);
        cutscenes.put(p.getUUID(), c);
        speedRun.remove(p.getUUID());
        fx(p, MobEffects.RESISTANCE, 7, 4);
        fx(p, MobEffects.INVISIBILITY, 6, 0);
    }

    private ItemStack redLeather(net.minecraft.world.item.Item item) {
        ItemStack stack = new ItemStack(item);
        stack.set(net.minecraft.core.component.DataComponents.DYED_COLOR,
                new net.minecraft.world.item.component.DyedItemColor(0xCC1111));
        return stack;
    }

    private void tickCutscenes(MinecraftServer server) {
        cutscenes.entrySet().removeIf(entry -> {
            Cutscene c = entry.getValue();
            ServerPlayer p = server.getPlayerList().getPlayer(entry.getKey());
            boolean stopped = p == null || !p.isAlive() || p.level() != c.ghost.level()
                    || !powerIdOf(p).equals("speedster");
            if (stopped || ++c.age > CUTSCENE_TICKS) {
                if (p != null) p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetCameraPacket(p));
                c.ghost.discard();
                c.camera.discard();
                Deque<Snapshot> past = speedPast.get(entry.getKey());
                if (!stopped && past != null && !past.isEmpty()) timeTravel(p, past);
                return true;
            }
            // The ghost runs backwards around a circle, faster and faster.
            double t = c.age / (double) CUTSCENE_TICKS;
            double angle = -(t * 2 + t * t * 6) * Math.PI;
            double x = c.center.x + Math.cos(angle) * 4;
            double z = c.center.z + Math.sin(angle) * 4;
            float yaw = (float) Math.toDegrees(angle) + 180f;
            c.ghost.snapTo(x, c.center.y, z, yaw, 0f);
            c.ghost.setYHeadRot(yaw);
            float swing = (float) Math.sin(c.age * 1.6) * 60f;
            c.ghost.setLeftLegPose(new net.minecraft.core.Rotations(swing, 0, 0));
            c.ghost.setRightLegPose(new net.minecraft.core.Rotations(-swing, 0, 0));
            c.ghost.setLeftArmPose(new net.minecraft.core.Rotations(-swing, 0, -5));
            c.ghost.setRightArmPose(new net.minecraft.core.Rotations(swing, 0, 5));

            // Camera trails behind the ghost, outside the circle and above it.
            double back = angle + 0.7;
            double camX = c.center.x + Math.cos(back) * 7;
            double camZ = c.center.z + Math.sin(back) * 7;
            double camY = c.center.y + 2.5;
            double dx = x - camX, dz = z - camZ, dy = c.center.y + 1.2 - (camY + 1.7);
            float camYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            float camPitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
            c.camera.snapTo(camX, camY, camZ, camYaw, camPitch);
            c.camera.setYHeadRot(camYaw);
            // Wait two ticks so the client knows about the camera before looking through it.
            if (c.age == 3) p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetCameraPacket(c.camera));

            ServerLevel level = (ServerLevel) c.ghost.level();
            if (c.age % Math.max(3, 12 - c.age / 10) == 0) {
                sound(level, x, c.center.y, z, SoundEvents.FIREWORK_ROCKET_LAUNCH, 1.0F, 0.6F + c.age / 80.0F);
            }
            // A lightning streak behind the runner.
            for (int k = 1; k <= 10; k++) {
                double a = angle + k * 0.12;
                level.sendParticles(ParticleTypes.END_ROD, c.center.x + Math.cos(a) * 4,
                        c.center.y + 0.4 + (k % 3) * 0.4, c.center.z + Math.sin(a) * 4, 1, 0.05, 0.1, 0.05, 0.0);
            }
            level.sendParticles(ParticleTypes.ELECTRIC_SPARK, x, c.center.y + 1, z, 20, 0.3, 0.6, 0.3, 0.2);
            level.sendParticles(ParticleTypes.PORTAL, c.center.x, c.center.y + 1, c.center.z, 30, 3.0, 1.0, 3.0, 0.5);
            return false;
        });
    }

    private void timeTravel(ServerPlayer p, Deque<Snapshot> past) {
        Snapshot s = past.peekFirst();
        int went = past.size(); // one snapshot per second, at most 3 minutes
        ServerLevel fromLevel = (ServerLevel) p.level();
        Vec3 from = p.position();
        // Someone may have built here since, so move up until there's room to stand.
        double y = s.y();
        for (int up = 0; up < 64; up++) {
            BlockPos feet = BlockPos.containing(s.x(), s.y() + up, s.z());
            BlockPos head = feet.above();
            if (s.level().getBlockState(feet).getCollisionShape(s.level(), feet).isEmpty()
                    && s.level().getBlockState(head).getCollisionShape(s.level(), head).isEmpty()) {
                y = s.y() + up;
                break;
            }
        }
        p.teleportTo(s.level(), s.x(), y, s.z(), Set.of(), p.getYRot(), p.getXRot(), true);
        if (s.health() > p.getHealth()) p.setHealth(Math.min(s.health(), p.getMaxHealth()));
        fx(p, MobEffects.SLOW_FALLING, 3, 0);
        rewindFx(p, fromLevel, from);
        sound(s.level(), s.x(), y, s.z(), SoundEvents.ENDERMAN_TELEPORT, 1.5F, 0.6F);
        burst(s.level(), ParticleTypes.ELECTRIC_SPARK, s.x(), y + 1.0, s.z(), 80, 0.4, 0.5);
        past.clear();
        speedRun.remove(p.getUUID());
        timeTravelReady.put(p.getUUID(), System.currentTimeMillis() + PAST_SECONDS * 1000L);
        p.sendSystemMessage(Component.literal(String.format("\u00a76\u00a7lYou ran %d:%02d into the past!", went / 60, went % 60)));
    }

    // ============================================================ SPEEDSTER: running on water

    /** Invisible footholds under Speedsters: block position -> ticks left. */
    private final Map<ServerLevel, Map<BlockPos, Integer>> waterSteps = new HashMap<>();

    /**
     * Puts invisible, water-filled barriers in the surface water under and ahead of a Speedster. It still
     * looks like water, but you can walk on it. They turn back into normal water half a second after you leave.
     */
    private void waterRun(ServerLevel level, ServerPlayer p) {
        Vec3 look = p.getLookAngle();
        Vec3 dir = new Vec3(look.x, 0.0, look.z);
        double len = dir.length();
        dir = len < 0.01 ? Vec3.ZERO : dir.scale(1.0 / len);
        int reach = p.isSprinting() ? 8 : 0;
        boolean stepping = false;
        for (int k = 0; k <= reach; k += 2) {
            BlockPos center = BlockPos.containing(p.getX() + dir.x * k, p.getY() - 0.5, p.getZ() + dir.z * k);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    BlockPos bp = center.offset(dx, 0, dz);
                    if (bp.getY() >= p.getBlockY()) continue; // never trap someone who is swimming
                    Map<BlockPos, Integer> mine = waterSteps.computeIfAbsent(level, l -> new HashMap<>());
                    if (!mine.containsKey(bp)) {
                        net.minecraft.world.level.block.state.BlockState st = level.getBlockState(bp);
                        if (!st.is(Blocks.WATER) || !st.getFluidState().isSource()) continue;
                        if (!level.getBlockState(bp.above()).isAir()) continue;
                        level.setBlockAndUpdate(bp, Blocks.BARRIER.defaultBlockState().setValue(
                                net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, true));
                    }
                    mine.put(bp.immutable(), 10);
                    stepping = true;
                }
            }
        }
        if (stepping && p.isSprinting()) {
            burst(level, ParticleTypes.SPLASH, p.getX(), p.getY() + 0.1, p.getZ(), 6, 0.4, 0.05);
        }
    }

    private void clearWaterSteps(boolean all) {
        waterSteps.forEach((level, steps) -> steps.entrySet().removeIf(step -> {
            int left = step.getValue() - 1;
            step.setValue(left);
            if (!all && left > 0) return false;
            if (level.getBlockState(step.getKey()).is(Blocks.BARRIER)) {
                level.setBlockAndUpdate(step.getKey(), Blocks.WATER.defaultBlockState());
            }
            return true;
        }));
    }

    // ============================================================ POWER UI (/power ui)

    private static final int UI_POWER = 4;
    private static final int UI_PASSIVE = 10;
    private static final int UI_AURA = 12;
    private static final int UI_SOUND = 14;
    private static final int UI_ALL = 16;
    private static final int UI_ABILITY = 29;
    private static final int UI_STATS = 31;
    private static final int UI_ULT = 33;
    private static final int UI_TRAIL_LABEL = 37;
    private static final int UI_TRAIL_FIRST = 38;
    private static final int UI_CLOSE = 49;

    private static final String[] TRAIL_IDS = {"none", "hearts", "notes", "magic"};
    private static final String[] TRAIL_NAMES = {"Trail off", "Heart trail", "Music trail", "Magic trail"};
    private static final int[] TRAIL_LEVEL = {1, 2, 3, 4};

    private static ParticleOptions trailParticle(String id) {
        return switch (id) {
            case "hearts" -> ParticleTypes.HEART;
            case "notes" -> ParticleTypes.NOTE;
            case "magic" -> ParticleTypes.ENCHANT;
            default -> null;
        };
    }

    private static int trailLevel(String id) {
        for (int i = 0; i < TRAIL_IDS.length; i++) {
            if (TRAIL_IDS[i].equals(id)) return TRAIL_LEVEL[i];
        }
        return 1;
    }

    private static net.minecraft.world.level.ItemLike trailItem(int i) {
        return switch (i) {
            case 1 -> Items.GOLDEN_APPLE;
            case 2 -> Items.MUSIC_DISC_CAT;
            case 3 -> Items.ENCHANTED_BOOK;
            default -> Items.PAPER;
        };
    }

    /** Like sound(), but silent when the caster turned cast sounds off in /power ui. */
    private void castSound(ServerPlayer p, ServerLevel level, double x, double y, double z,
                           SoundEvent sound, float volume, float pitch) {
        if (soundsOff.contains(p.getUUID())) return;
        sound(level, x, y, z, sound, volume, pitch);
    }

    private static Component loreLine(String text) {
        return Component.literal(text).withStyle(style -> style.withItalic(false));
    }

    private static void addWrapped(List<Component> out, String color, String text) {
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ")) {
            if (line.length() > 0 && line.length() + word.length() > 38) {
                out.add(loreLine(color + line));
                line.setLength(0);
            }
            if (line.length() > 0) line.append(' ');
            line.append(word);
        }
        if (line.length() > 0) out.add(loreLine(color + line));
    }

    private static ItemStack uiIcon(net.minecraft.world.level.ItemLike item, String name, List<Component> lore) {
        ItemStack stack = new ItemStack(item);
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, loreLine(name));
        if (!lore.isEmpty()) {
            stack.set(net.minecraft.core.component.DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(lore));
        }
        return stack;
    }

    /** A clock showing the seconds left (up to 64) while cooling down, otherwise the normal icon. */
    private static ItemStack cooldownIcon(net.minecraft.world.level.ItemLike item, String name,
                                          List<Component> lore, Long ready) {
        long left = ready == null ? 0 : (ready - System.currentTimeMillis() + 999) / 1000;
        if (left <= 0) return uiIcon(item, name, lore);
        ItemStack stack = uiIcon(Items.CLOCK, name, lore);
        stack.setCount((int) Math.min(64, left));
        return stack;
    }

    private static ItemStack toggleIcon(boolean on, net.minecraft.world.level.ItemLike onItem,
                                        net.minecraft.world.level.ItemLike offItem, String label, String detail) {
        List<Component> lore = new ArrayList<>();
        addWrapped(lore, "\u00a77", detail);
        lore.add(loreLine("\u00a7eClick to turn " + (on ? "off" : "on") + "."));
        return uiIcon(on ? onItem : offItem, (on ? "\u00a7a" : "\u00a7c") + label + ": " + (on ? "ON" : "OFF"), lore);
    }

    /** Turns a setting on or off. Returns true when it is now ON. */
    private static boolean flipOff(Set<UUID> off, UUID id) {
        if (off.remove(id)) return true;
        off.add(id);
        return false;
    }

    private void fillUi(ServerPlayer p, net.minecraft.world.SimpleContainer icons) {
        UUID id = p.getUUID();
        State st = states.get(id);
        Power power = st == null ? null : powers.get(st.powerId);
        if (power == null) return;
        for (int i = 0; i < MENU_SIZE; i++) icons.setItem(i, uiIcon(Items.IRON_BARS, " ", List.of()));

        // Your power
        List<Component> info = new ArrayList<>();
        addWrapped(info, "\u00a7a", "+ " + power.upside());
        addWrapped(info, "\u00a7c", "- " + power.downside());
        info.add(loreLine("\u00a76Level " + st.level + " \u00a77(" + st.xp + " xp)"));
        Body body = bodies.get(power.id());
        if (body != null) addWrapped(info, "\u00a7b", "Body: " + body.text());
        if (power.id().equals("dragon")) addDragonInfo(id, info);
        if (power.id().equals("speedster")) {
            Deque<Snapshot> past = speedPast.get(id);
            int stored = past == null ? 0 : past.size();
            long wait = (timeTravelReady.getOrDefault(id, 0L) - System.currentTimeMillis() + 999) / 1000;
            info.add(loreLine(wait > 0 ? String.format("\u00a7cTime travel in %d:%02d", wait / 60, wait % 60)
                    : String.format("\u00a7aTime travel ready: %d:%02d back", stored / 60, stored % 60)));
        }
        icons.setItem(UI_POWER, uiIcon(isEpic(power.id()) ? Items.NETHER_STAR
                : isRare(power.id()) ? Items.DIAMOND : Items.TOTEM_OF_UNDYING,
                "\u00a7e\u00a7l" + power.name(), info));

        // Toggles
        String passive = passives.get(power.id());
        icons.setItem(UI_PASSIVE, toggleIcon(!passivesOff.contains(id), Items.EMERALD, Items.BARRIER, "Passives",
                (passive == null ? "Your power has no passive." : passive)
                        + " Only your hit, hurt, kill and tick bonuses switch off. Potion buffs and your body stay."));
        icons.setItem(UI_AURA, toggleIcon(!auraOff.contains(id), Items.BLAZE_POWDER, Items.GUNPOWDER, "Aura particles",
                "The particles that swirl around you all the time."));
        icons.setItem(UI_SOUND, toggleIcon(!soundsOff.contains(id), Items.NOTE_BLOCK, Items.BARRIER, "Cast sounds",
                "The sounds your ability and ultimate make."));
        icons.setItem(UI_ALL, uiIcon(Items.BOOK, "\u00a7fAll powers",
                List.of(loreLine("\u00a77Browse every power and read about it."))));

        // Ability and ultimate buttons
        Ability ability = abilities.get(power.id());
        List<Component> abilityLore = new ArrayList<>();
        if (ability == null) {
            abilityLore.add(loreLine("\u00a77Your power has no ability."));
        } else {
            addWrapped(abilityLore, "\u00a77", ability.text());
            Long ready = nextUse.get(id);
            abilityLore.add(loreLine(ready != null && ready > System.currentTimeMillis()
                    ? "\u00a7cReady in " + timeLeft(ready) : "\u00a7aReady! Click to use."));
        }
        icons.setItem(UI_ABILITY, cooldownIcon(Items.BLAZE_ROD, "\u00a7eAbility", abilityLore, nextUse.get(id)));

        Ultimate ult = ultimates.get(power.id());
        List<Component> ultLore = new ArrayList<>();
        if (ult == null) {
            ultLore.add(loreLine("\u00a77Your power has no ultimate."));
        } else {
            addWrapped(ultLore, "\u00a77", ult.text());
            Long ready = ultNextUse.get(id);
            ultLore.add(loreLine(ready != null && ready > System.currentTimeMillis()
                    ? "\u00a7cReady in " + timeLeft(ready) : "\u00a7aReady! Click to use."));
        }
        icons.setItem(UI_ULT, cooldownIcon(Items.END_CRYSTAL, "\u00a7cUltimate", ultLore, ultNextUse.get(id)));

        Stats mine = statsOf(id);
        icons.setItem(UI_STATS, uiIcon(Items.NAME_TAG, "\u00a76Your stats", List.of(
                loreLine("\u00a77Kills: \u00a7e" + mine.kills),
                loreLine("\u00a77Deaths: \u00a7e" + mine.deaths),
                loreLine("\u00a77Abilities used: \u00a7e" + mine.abilities),
                loreLine("\u00a77Ultimates used: \u00a7e" + mine.ultimates))));

        // Cosmetic trails, unlocked by leveling up
        icons.setItem(UI_TRAIL_LABEL, uiIcon(Items.FIREWORK_STAR, "\u00a7dCosmetic trails", List.of(
                loreLine("\u00a77A particle trail behind you."),
                loreLine("\u00a77Unlocked by leveling up. Just for looks."))));
        String picked = trails.getOrDefault(id, "none");
        for (int i = 0; i < TRAIL_IDS.length; i++) {
            boolean locked = st.level < TRAIL_LEVEL[i];
            boolean chosen = TRAIL_IDS[i].equals(picked);
            icons.setItem(UI_TRAIL_FIRST + i, uiIcon(locked ? Items.BARRIER : trailItem(i),
                    (chosen ? "\u00a7a" : locked ? "\u00a78" : "\u00a7f") + TRAIL_NAMES[i],
                    List.of(loreLine(chosen ? (i == 0 ? "\u00a7aSelected" : "\u00a7aSelected \u00a77(click again to turn off)") : locked
                            ? "\u00a7cUnlocks at level " + TRAIL_LEVEL[i] : "\u00a7eClick to use"))));
        }

        icons.setItem(UI_CLOSE, uiIcon(Items.BARRIER, "\u00a7cClose", List.of()));
    }

    private int openPowerUi(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        State st = states.get(p.getUUID());
        if (st == null || !powers.containsKey(st.powerId)) {
            ctx.getSource().sendFailure(Component.literal("You don't have a power yet."));
            return 0;
        }
        net.minecraft.world.SimpleContainer icons = new net.minecraft.world.SimpleContainer(MENU_SIZE);
        fillUi(p, icons);
        p.openMenu(new net.minecraft.world.SimpleMenuProvider(
                (containerId, inventory, player) -> new PowerMenu(containerId, inventory, icons,
                        slot -> clickUi(p, icons, slot)),
                Component.literal("Your Power")));
        openUis.put(p.getUUID(), new OpenUi(p.containerMenu, icons));
        return 1;
    }

    private record OpenUi(Object menu, net.minecraft.world.SimpleContainer icons) {}

    private final Map<UUID, OpenUi> openUis = new HashMap<>();

    /** Redraws open menus every second so the timers count down. */
    private void refreshOpenUis(MinecraftServer server) {
        if (server.getTickCount() % 20 != 0) return;
        openUis.entrySet().removeIf(entry -> {
            ServerPlayer p = server.getPlayerList().getPlayer(entry.getKey());
            if (p == null || p.containerMenu != entry.getValue().menu()) return true;
            fillUi(p, entry.getValue().icons());
            return false;
        });
    }

    private void clickUi(ServerPlayer p, net.minecraft.world.SimpleContainer icons, int slot) {
        UUID id = p.getUUID();
        State st = states.get(id);
        if (st == null) return;
        MinecraftServer server = ((ServerLevel) p.level()).getServer();
        switch (slot) {
            case UI_PASSIVE -> {
                boolean on = flipOff(passivesOff, id);
                if (!on && powerIdOf(p).equals("ghost")) revokeFlight(p);
                p.sendSystemMessage(Component.literal("\u00a77Passives: " + (on ? "\u00a7aON" : "\u00a7cOFF")));
            }
            case UI_AURA -> {
                boolean on = flipOff(auraOff, id);
                p.sendSystemMessage(Component.literal("\u00a77Aura particles: " + (on ? "\u00a7aON" : "\u00a7cOFF")));
            }
            case UI_SOUND -> {
                boolean on = flipOff(soundsOff, id);
                p.sendSystemMessage(Component.literal("\u00a77Cast sounds: " + (on ? "\u00a7aON" : "\u00a7cOFF")));
            }
            case UI_ALL -> {
                uiLater.add(() -> openPowerList(p));
                return;
            }
            case UI_ABILITY -> {
                uiLater.add(() -> {
                    p.closeContainer();
                    server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "ability");
                });
                return;
            }
            case UI_ULT -> {
                uiLater.add(() -> {
                    p.closeContainer();
                    server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), "ultimate");
                });
                return;
            }
            case UI_CLOSE -> {
                uiLater.add(p::closeContainer);
                return;
            }
            default -> {
                int t = slot - UI_TRAIL_FIRST;
                if (t < 0 || t >= TRAIL_IDS.length) return;
                if (st.level < TRAIL_LEVEL[t]) {
                    denyFx(p);
                    p.sendSystemMessage(Component.literal("\u00a7cThat trail unlocks at level " + TRAIL_LEVEL[t] + "."));
                    return;
                }
                if (t == 0 || TRAIL_IDS[t].equals(trails.get(id))) trails.remove(id);
                else trails.put(id, TRAIL_IDS[t]);
            }
        }
        playersDirty = true;
        cue(p, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.5F, 1.6F);
        fillUi(p, icons);
    }

    // ============================================================ FUN POWERS: Chef, Bee, Bard, Creeper, Axolotl

    private void registerFunPowers() {
        // ========================================================= CHEF
        add("Chef", "Well fed and sturdy. Your cooking heals the people around you.",
                List.of(MobEffects.HEALTH_BOOST), 0,
                "Too busy cooking to fight: weak punches.", List.of(MobEffects.WEAKNESS), 0);
        body("chef", "Round and sturdy from tasting everything.",
                mod("health", Attributes.MAX_HEALTH, ADD, 2), mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.1));
        passive("chef", "Fresh Meat: 30% of your kills give you 2 cooked beef.");
        ability("chef", "Feast: you and players within 8 blocks heal 2 hearts and get a full belly and Regeneration II for 6 seconds, and you get 3 cooked beef.", 45, (p, server) -> {
            for (ServerPlayer guest : playersNear(p, server, 8.0)) {
                guest.heal(4.0F);
                fx(guest, MobEffects.SATURATION, 1, 0);
                fx(guest, MobEffects.REGENERATION, 6, 1);
                burst((ServerLevel) guest.level(), ParticleTypes.HAPPY_VILLAGER, guest.getX(), guest.getY() + 1.0, guest.getZ(), 8, 0.4, 0.0);
            }
            giveItem(p, new ItemStack(Items.COOKED_BEEF, 3));
        });
        ultimate("chef", "Banquet: players within 12 blocks heal 8 hearts, get Regeneration II and Absorption II for 12 seconds, and get a golden carrot and a pumpkin pie.", 300, (p, server) -> {
            for (ServerPlayer guest : playersNear(p, server, 12.0)) {
                guest.heal(16.0F);
                fx(guest, MobEffects.SATURATION, 1, 0);
                fx(guest, MobEffects.REGENERATION, 12, 1);
                fx(guest, MobEffects.ABSORPTION, 12, 1);
                giveItem(guest, new ItemStack(Items.GOLDEN_CARROT, 1));
                giveItem(guest, new ItemStack(Items.PUMPKIN_PIE, 1));
                guest.sendSystemMessage(Component.literal("\u00a76" + p.getName().getString() + " \u00a77served you a banquet!"));
            }
        });
        theme("chef", ParticleTypes.HAPPY_VILLAGER, ParticleTypes.SMOKE, SoundEvents.VILLAGER_TRADE, 0.8F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);

        // ========================================================= BEE
        add("Bee", "Tiny and quick, and you float down gently. Anyone who hurts you gets stung.",
                List.of(MobEffects.SPEED, MobEffects.SLOW_FALLING), 0,
                "Honey makes digging sluggish.", List.of(MobEffects.MINING_FATIGUE), 0);
        body("bee", "Small and fuzzy with fragile wings.",
                mod("scale", Attributes.SCALE, MULT, -0.25), mod("health", Attributes.MAX_HEALTH, ADD, -2),
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.05));
        passive("bee", "Sting Back: whoever hurts you is poisoned for 4 seconds.");
        ability("bee", "Swarm: everything within 7 blocks that isn't a friend gets Poison for 5 seconds, Slowness II for 4 seconds and a glowing outline.", 35, (p, server) -> {
            for (LivingEntity e : nearby(p, 7.0)) {
                fx(e, MobEffects.POISON, 5, 0);
                fx(e, MobEffects.SLOWNESS, 4, 1);
                fx(e, MobEffects.GLOWING, 5, 0);
            }
        });
        ultimate("bee", "Hive Mind: everything within 12 blocks that isn't a friend gets Poison II, Slowness II and Weakness for 8 seconds. You get Speed III, Slow Falling and Absorption for 15 seconds.", 240, (p, server) -> {
            for (LivingEntity e : nearby(p, 12.0)) {
                fx(e, MobEffects.POISON, 8, 1);
                fx(e, MobEffects.SLOWNESS, 8, 1);
                fx(e, MobEffects.WEAKNESS, 8, 0);
            }
            fx(p, MobEffects.SPEED, 15, 2);
            fx(p, MobEffects.SLOW_FALLING, 15, 0);
            fx(p, MobEffects.ABSORPTION, 15, 0);
        });
        theme("bee", ParticleTypes.FALLING_HONEY, ParticleTypes.WAX_ON, SoundEvents.BEE_STING, 1.4F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);

        // ========================================================= BARD
        add("Bard", "Your music lifts the mood: players near you move a little faster.",
                List.of(MobEffects.SPEED), 0,
                "Tone deaf in a fight: weak punches.", List.of(MobEffects.WEAKNESS), 0);
        body("bard", "Light on your feet.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.05), mod("health", Attributes.MAX_HEALTH, ADD, 2));
        passive("bard", "Catchy Tune: players within 6 blocks of you get Speed I.");
        ability("bard", "Power Ballad: players within 10 blocks get Speed II, Haste II and Regeneration for 10 seconds, while enemies within 10 blocks get Nausea and Slowness for 5 seconds.", 40, (p, server) -> {
            for (ServerPlayer fan : playersNear(p, server, 10.0)) {
                fx(fan, MobEffects.SPEED, 10, 1);
                fx(fan, MobEffects.HASTE, 10, 1);
                fx(fan, MobEffects.REGENERATION, 10, 0);
            }
            for (LivingEntity e : nearby(p, 10.0)) {
                fx(e, MobEffects.NAUSEA, 5, 0);
                fx(e, MobEffects.SLOWNESS, 5, 0);
            }
        });
        ultimate("bard", "Encore: players within 14 blocks get Strength II, Speed II, Resistance and Regeneration II for 15 seconds, while enemies within 14 blocks get Slowness II, Nausea and Weakness for 8 seconds.", 300, (p, server) -> {
            for (ServerPlayer fan : playersNear(p, server, 14.0)) {
                fx(fan, MobEffects.STRENGTH, 15, 1);
                fx(fan, MobEffects.SPEED, 15, 1);
                fx(fan, MobEffects.RESISTANCE, 15, 0);
                fx(fan, MobEffects.REGENERATION, 15, 1);
            }
            for (LivingEntity e : nearby(p, 14.0)) {
                fx(e, MobEffects.SLOWNESS, 8, 1);
                fx(e, MobEffects.NAUSEA, 8, 0);
                fx(e, MobEffects.WEAKNESS, 8, 0);
            }
        });
        theme("bard", ParticleTypes.NOTE, ParticleTypes.ENCHANT, SoundEvents.AMETHYST_BLOCK_RESONATE, 1.2F, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE);

        // ========================================================= CREEPER
        add("Creeper", "Tough and explosive: sometimes whoever hits you gets blasted away. It never breaks blocks.",
                List.of(MobEffects.RESISTANCE), 0,
                "Hissing gives you away: you glow.", List.of(MobEffects.GLOWING), 0);
        body("creeper", "Lanky, green and hard to knock over.",
                mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.2), mod("health", Attributes.MAX_HEALTH, ADD, 2));
        passive("creeper", "Hiss: 25% of the time someone hits you they get blasted 4 blocks away.");
        ability("creeper", "Boom: everything within 5 blocks that isn't a friend is blasted 6 blocks away and takes 3 hearts of damage. You get Resistance III for 3 seconds. No block damage.", 30, (p, server) -> {
            ServerLevel level = (ServerLevel) p.level();
            for (LivingEntity e : nearby(p, 5.0)) {
                pushAway(level, e, p, 6.0);
                e.hurtServer(level, level.damageSources().indirectMagic(p, p), 6.0F);
            }
            fx(p, MobEffects.RESISTANCE, 3, 2);
            burst(level, ParticleTypes.EXPLOSION, p.getX(), p.getY() + 1.0, p.getZ(), 4, 0.8, 0.0);
        });
        ultimate("creeper", "Big Boom: everything within 10 blocks that isn't a friend is blasted 10 blocks away and takes 6 hearts of damage. You get Resistance III for 6 seconds. No block damage.", 240, (p, server) -> {
            ServerLevel level = (ServerLevel) p.level();
            for (LivingEntity e : nearby(p, 10.0)) {
                pushAway(level, e, p, 10.0);
                e.hurtServer(level, level.damageSources().indirectMagic(p, p), 12.0F);
            }
            fx(p, MobEffects.RESISTANCE, 6, 2);
            burst(level, ParticleTypes.EXPLOSION, p.getX(), p.getY() + 1.0, p.getZ(), 10, 2.0, 0.0);
        });
        theme("creeper", ParticleTypes.SMOKE, ParticleTypes.EXPLOSION, SoundEvents.CREEPER_PRIMED, 1.0F, SoundEvents.LIGHTNING_BOLT_IMPACT);

        // ========================================================= AXOLOTL
        add("Axolotl", "Calm and squishy: you breathe underwater, and when you're nearly dead you play dead and heal.",
                List.of(MobEffects.WATER_BREATHING), 0,
                "Dry skin makes you a bit slow.", List.of(MobEffects.SLOWNESS), 0);
        body("axolotl", "Small, squishy and extra healthy.",
                mod("scale", Attributes.SCALE, MULT, -0.15), mod("health", Attributes.MAX_HEALTH, ADD, 4));
        passive("axolotl", "Play Dead: at 2 hearts or less you get Regeneration II and Resistance for 4 seconds, refreshed every second.");
        ability("axolotl", "Splash: players within 8 blocks get Regeneration II for 8 seconds and Water Breathing for 20 seconds, while enemies within 8 blocks get Slowness II for 4 seconds.", 35, (p, server) -> {
            for (ServerPlayer friend : playersNear(p, server, 8.0)) {
                fx(friend, MobEffects.REGENERATION, 8, 1);
                fx(friend, MobEffects.WATER_BREATHING, 20, 0);
            }
            for (LivingEntity e : nearby(p, 8.0)) fx(e, MobEffects.SLOWNESS, 4, 1);
        });
        ultimate("axolotl", "Tidal Hug: players within 12 blocks heal 8 hearts and get Regeneration III and Resistance II for 10 seconds, and you get Absorption III for 15 seconds.", 300, (p, server) -> {
            for (ServerPlayer friend : playersNear(p, server, 12.0)) {
                friend.heal(16.0F);
                fx(friend, MobEffects.REGENERATION, 10, 2);
                fx(friend, MobEffects.RESISTANCE, 10, 1);
            }
            fx(p, MobEffects.ABSORPTION, 15, 2);
        });
        theme("axolotl", ParticleTypes.BUBBLE, ParticleTypes.SPLASH, SoundEvents.AXOLOTL_SPLASH, 1.0F, SoundEvents.BEACON_POWER_SELECT);
    }

    // ============================================================ ENGINEER

    private static float TURRET_DAMAGE = 4.0F;
    private static double TURRET_RANGE = 12.0;

    private static final class Turret {
        final ServerLevel level;
        final Vec3 pos;
        int ticksLeft;
        int age;

        Turret(ServerLevel level, Vec3 pos, int seconds, int fireOffset) {
            this.level = level;
            this.pos = pos;
            this.ticksLeft = seconds * 20;
            this.age = fireOffset;
        }
    }

    /** Engineer: each owner's active turrets. Kept in memory only. */
    private final Map<UUID, List<Turret>> turrets = new HashMap<>();

    private void registerEngineer() {
        add("Engineer", "You mine fast and build turrets that fight for you. Standing near one protects you.",
                List.of(MobEffects.HASTE), 0,
                "You're fragile away from your turret.", List.of(), 0);
        body("engineer", "Soft from too long at the workbench: two hearts fewer.",
                mod("health", Attributes.MAX_HEALTH, ADD, -4));
        passive("engineer", "Home Base: within 6 blocks of your turret you get Resistance II.");
        ability("engineer", "Deploy Turret: places a turret where you stand for 20 seconds. It shoots monsters and players within 12 blocks.", 30, (p, server) -> {
            List<Turret> mine = new ArrayList<>();
            mine.add(new Turret((ServerLevel) p.level(), p.position(), 20, 0));
            turrets.put(p.getUUID(), mine);
            mine.forEach(this::deployFx);
        });
        ultimate("engineer", "Turret Array: places three turrets around you for 15 seconds.", 300, (p, server) -> {
            List<Turret> mine = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                double a = TAU * i / 3;
                mine.add(new Turret((ServerLevel) p.level(),
                        p.position().add(Math.cos(a) * 3.0, 0.0, Math.sin(a) * 3.0), 15, i * 7));
            }
            turrets.put(p.getUUID(), mine);
            mine.forEach(this::deployFx);
        });
        ServerTickEvents.END_SERVER_TICK.register(this::tickTurrets);
    }

    private void tickTurrets(MinecraftServer server) {
        for (UUID id : new ArrayList<>(turrets.keySet())) {
            ServerPlayer owner = server.getPlayerList().getPlayer(id);
            if (owner == null || !owner.isAlive() || !powerIdOf(owner).equals("engineer")) {
                turrets.remove(id);
                continue;
            }
            List<Turret> mine = turrets.get(id);
            for (Turret t : new ArrayList<>(mine)) {
                if (--t.ticksLeft <= 0) {
                    mine.remove(t);
                    powerDownFx(t);
                    owner.sendSystemMessage(Component.literal("\u00a77Your turret powered down."));
                    continue;
                }
                t.age++;
                if (t.age % 4 == 0) {
                    // The post, plus a head with two arms that spin around it.
                    for (double h = 0.1; h <= 1.0; h += 0.3) dot(t.level, ParticleTypes.CRIT, t.pos.x, t.pos.y + h, t.pos.z);
                    double spin = t.age * 0.15;
                    for (int arm = 0; arm < 2; arm++) {
                        double a = spin + Math.PI * arm;
                        dot(t.level, ParticleTypes.ELECTRIC_SPARK,
                                t.pos.x + Math.cos(a) * 0.5, t.pos.y + 1.2, t.pos.z + Math.sin(a) * 0.5);
                    }
                }
                if (t.age % 40 == 10) sound(t.level, t.pos.x, t.pos.y, t.pos.z, SoundEvents.AMETHYST_BLOCK_CHIME, 0.3F, 0.6F);
                if (t.ticksLeft == 60) sound(t.level, t.pos.x, t.pos.y, t.pos.z, SoundEvents.BEACON_POWER_SELECT, 0.6F, 1.8F);
                if (t.age % 20 == 0) fireTurret(owner, t);
            }
            if (mine.isEmpty()) turrets.remove(id);
        }
    }

    /** Shoots the closest monster or player that the turret can see. Never the owner. */
    private void fireTurret(ServerPlayer owner, Turret t) {
        Vec3 muzzle = t.pos.add(0.0, 1.2, 0.0);
        LivingEntity best = null;
        double bestDist = TURRET_RANGE * TURRET_RANGE;
        for (LivingEntity e : t.level.getEntitiesOfClass(LivingEntity.class,
                new net.minecraft.world.phys.AABB(BlockPos.containing(muzzle)).inflate(TURRET_RANGE))) {
            if (e == owner || !e.isAlive() || isFriend(owner, e)) continue;
            if (!(e instanceof net.minecraft.world.entity.monster.Enemy) && !(e instanceof ServerPlayer)) continue;
            if (e instanceof ServerPlayer other && (other.isCreative() || other.isSpectator())) continue;
            double dist = mid(e).distanceToSqr(muzzle);
            if (dist > bestDist) continue;
            net.minecraft.world.phys.HitResult wall = t.level.clip(new net.minecraft.world.level.ClipContext(
                    muzzle, mid(e), net.minecraft.world.level.ClipContext.Block.COLLIDER,
                    net.minecraft.world.level.ClipContext.Fluid.NONE, owner));
            if (wall.getType() != net.minecraft.world.phys.HitResult.Type.MISS) continue;
            best = e;
            bestDist = dist;
        }
        if (best == null) return;
        // A bolt that flies to the target over 4 ticks, with a muzzle flash and an impact burst.
        ServerLevel level = t.level;
        Vec3 hit = mid(best);
        Vec3 path = hit.subtract(muzzle);
        burst(level, ParticleTypes.SMOKE, muzzle.x, muzzle.y, muzzle.z, 5, 0.1, 0.02);
        animate(4, tick -> {
            line(level, ParticleTypes.CRIT, muzzle.add(path.scale(tick / 4.0)), muzzle.add(path.scale((tick + 1) / 4.0)), 0.3);
            if (tick == 3) {
                burst(level, ParticleTypes.ENCHANTED_HIT, hit.x, hit.y, hit.z, 10, 0.2, 0.1);
                sound(level, hit.x, hit.y, hit.z, SoundEvents.PLAYER_ATTACK_CRIT, 0.6F, 1.5F);
            }
        });
        sound(t.level, t.pos.x, t.pos.y, t.pos.z, SoundEvents.ARROW_SHOOT, 0.6F, 1.4F);
        best.hurtServer(t.level, t.level.damageSources().indirectMagic(owner, owner), TURRET_DAMAGE);
    }

    /** The turret assembles from the ground up while a ring closes in around it. */
    private void deployFx(Turret t) {
        sound(t.level, t.pos.x, t.pos.y, t.pos.z, SoundEvents.ANVIL_LAND, 0.5F, 1.8F);
        animate(12, tick -> {
            ring(t.level, ParticleTypes.ELECTRIC_SPARK, t.pos.x, t.pos.y + 0.1, t.pos.z, 2.0 - tick * 0.15, 20);
            dot(t.level, ParticleTypes.END_ROD, t.pos.x, t.pos.y + tick * 0.1, t.pos.z);
            if (tick % 4 == 3) sound(t.level, t.pos.x, t.pos.y, t.pos.z, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.5F, 0.8F + tick * 0.08F);
        });
    }

    private void powerDownFx(Turret t) {
        sound(t.level, t.pos.x, t.pos.y, t.pos.z, SoundEvents.BEACON_DEACTIVATE, 0.7F, 1.6F);
        burst(t.level, ParticleTypes.LARGE_SMOKE, t.pos.x, t.pos.y + 0.8, t.pos.z, 15, 0.3, 0.02);
    }

    private void registerNewPowers() {
        // ============================================================ FROST
        add("Frost", "Cold and tough: you take less damage, a freezing aura slows everyone close to you, and your hits freeze targets.",
                List.of(MobEffects.RESISTANCE), 0,
                "Your cold blood makes you sluggish.", List.of(MobEffects.SLOWNESS), 0);
        body("frost", "Frozen giant: extra health and armor.",
                mod("scale", Attributes.SCALE, MULT, 0.1), mod("health", Attributes.MAX_HEALTH, ADD, 4),
                mod("armor", Attributes.ARMOR, ADD, 2), mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.2));
        passive("frost", "Cold Aura: everything within 4 blocks is slowed, and your hits freeze targets (Slowness III and Mining Fatigue for 3 seconds).");
        ability("frost", "Blizzard: everything within 8 blocks gets Slowness V, Mining Fatigue III and Blindness for 5 seconds, and you get Resistance III and Speed II for 8 seconds. The ground within 8 blocks gets covered in snow and water turns to ice.", 30, (p, server) -> {
            freezeArea((ServerLevel) p.level(), p.position(), 8.0);
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.SLOWNESS, 5, 4);
                fx(e, MobEffects.MINING_FATIGUE, 5, 2);
                fx(e, MobEffects.BLINDNESS, 5, 0);
            }
            fx(p, MobEffects.RESISTANCE, 8, 2);
            fx(p, MobEffects.SPEED, 8, 1);
        });
        ultimate("frost", "Absolute Zero: everything within 15 blocks is frozen solid (Slowness VII, Weakness II and Mining Fatigue III) for 8 seconds, and you get Resistance IV, Regeneration II and Speed III for 12 seconds. Water within 15 blocks freezes and the ground is covered in snow.", 300, (p, server) -> {
            freezeArea((ServerLevel) p.level(), p.position(), 15.0);
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.SLOWNESS, 8, 6);
                fx(e, MobEffects.WEAKNESS, 8, 1);
                fx(e, MobEffects.MINING_FATIGUE, 8, 2);
            }
            fx(p, MobEffects.RESISTANCE, 12, 3);
            fx(p, MobEffects.REGENERATION, 12, 1);
            fx(p, MobEffects.SPEED, 12, 2);
        });

        // ====================================================== STORMCALLER
        add("Stormcaller", "Wind and thunder answer you: you're quick and mine fast, and rain makes you far stronger.",
                List.of(MobEffects.SPEED, MobEffects.HASTE), 0,
                "Static crackles through your arms: your punches are weak.", List.of(MobEffects.WEAKNESS), 0);
        body("stormcaller", "Light as the wind: fast, springy and soft landings.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15), mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.2),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 10));
        passive("stormcaller", "Static Shock: when you take damage there's a 25% chance everything within 4 blocks is Slowed and Weakened. In the rain you get Strength II and Speed III.");
        ability("stormcaller", "Gust: everything within 10 blocks is thrown into the air (Levitation for 2 seconds) and Slowed for 5 seconds, and you get Speed III and Slow Falling for 8 seconds. Lightning strikes up to 2 things near you.", 30, (p, server) -> {
            List<LivingEntity> bolts = new ArrayList<>(nearby(p, 10.0));
            Collections.shuffle(bolts, random);
            for (int i = 0; i < Math.min(2, bolts.size()); i++) strike((ServerLevel) p.level(), bolts.get(i));
            for (LivingEntity e : nearby(p, 10.0)) {
                fx(e, MobEffects.LEVITATION, 2, 0);
                fx(e, MobEffects.SLOWNESS, 5, 1);
            }
            fx(p, MobEffects.SPEED, 8, 2);
            fx(p, MobEffects.SLOW_FALLING, 8, 0);
        });
        ultimate("stormcaller", "Tempest: everything within 15 blocks is lifted (Levitation for 3 seconds), Blinded and Weakened II for 6 seconds, and you get Speed IV, Strength III, Resistance II and Slow Falling for 15 seconds. Lightning strikes up to 6 things within 15 blocks.", 300, (p, server) -> {
            List<LivingEntity> bolts = new ArrayList<>(nearby(p, 15.0));
            Collections.shuffle(bolts, random);
            for (int i = 0; i < Math.min(6, bolts.size()); i++) strike((ServerLevel) p.level(), bolts.get(i));
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.LEVITATION, 3, 0);
                fx(e, MobEffects.BLINDNESS, 6, 0);
                fx(e, MobEffects.WEAKNESS, 6, 1);
            }
            fx(p, MobEffects.SPEED, 15, 3);
            fx(p, MobEffects.STRENGTH, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 1);
            fx(p, MobEffects.SLOW_FALLING, 15, 0);
        });

        // ====================================================== NECROMANCER
        add("Necromancer", "The dead serve you: you see in the dark, your hits wither enemies, and kills heal you.",
                List.of(MobEffects.NIGHT_VISION, MobEffects.RESISTANCE), 0,
                "Death clings to you: you're frail and always hungry.", List.of(MobEffects.WEAKNESS, MobEffects.HUNGER), 0);
        body("necromancer", "Pale and gaunt, but the dead hit hard.",
                mod("health", Attributes.MAX_HEALTH, ADD, 2), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2));
        passive("necromancer", "Soul Harvest: your hits Wither targets for 3 seconds, and every kill heals you 2 hearts and gives Absorption.");
        ability("necromancer", "Soul Drain: everything within 8 blocks is Withered and Slowed for 5 seconds and you heal 1 heart for each one (up to 6 hearts).", 30, (p, server) -> {
            int count = 0;
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.WITHER, 5, 0);
                fx(e, MobEffects.SLOWNESS, 5, 0);
                count++;
            }
            p.heal(Math.min(12.0F, 2.0F * count));
            if (count == 0) p.sendSystemMessage(Component.literal("\u00a77Nobody close enough to drain."));
        });
        ultimate("necromancer", "Army of the Dead: everything within 15 blocks gets Wither II, Weakness II, Slowness II and Blindness for 6 seconds, and you get Absorption V, Strength III, Regeneration III and Resistance II for 15 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.WITHER, 6, 1);
                fx(e, MobEffects.WEAKNESS, 6, 1);
                fx(e, MobEffects.SLOWNESS, 6, 1);
                fx(e, MobEffects.BLINDNESS, 6, 0);
            }
            fx(p, MobEffects.ABSORPTION, 15, 4);
            fx(p, MobEffects.STRENGTH, 15, 2);
            fx(p, MobEffects.REGENERATION, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 1);
        });

        // ========================================================= SAMURAI
        add("Samurai", "Disciplined warrior: strong and fast, and every hit sharpens you further.",
                List.of(MobEffects.STRENGTH, MobEffects.SPEED), 0,
                "Your hands know only the sword: you mine slowly.", List.of(MobEffects.MINING_FATIGUE), 0);
        body("samurai", "Honed blade arms: faster, harder strikes and a longer sword reach.",
                mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1.5), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 0.5), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1));
        passive("samurai", "Focus: every hit you land gives you Strength II and Speed II for 4 seconds.");
        ability("samurai", "Iaido Slash: dash up to 10 blocks forward, then everything within 4 blocks of you is Weakened and Slowed for 4 seconds and you get Strength III for 6 seconds.", 20, (p, server) -> {
            blink(p, 10);
            for (LivingEntity e : nearby(p, 4.0)) {
                fx(e, MobEffects.WEAKNESS, 4, 0);
                fx(e, MobEffects.SLOWNESS, 4, 1);
            }
            fx(p, MobEffects.STRENGTH, 6, 2);
        });
        ultimate("samurai", "Thousand Cuts: you get Strength IV, Speed IV, Haste IV and Resistance II for 12 seconds, and everything within 8 blocks is Slowed and Weakened for 6 seconds.", 300, (p, server) -> {
            fx(p, MobEffects.STRENGTH, 12, 3);
            fx(p, MobEffects.SPEED, 12, 3);
            fx(p, MobEffects.HASTE, 12, 3);
            fx(p, MobEffects.RESISTANCE, 12, 1);
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.SLOWNESS, 6, 1);
                fx(e, MobEffects.WEAKNESS, 6, 1);
            }
        });

        // ========================================================= SHADOW
        add("Shadow", "Stalk from the darkness: great night vision and speed, and sneaking turns you invisible.",
                List.of(MobEffects.NIGHT_VISION, MobEffects.SPEED), 0,
                "Daylight is not kind to you: your punches are weak.", List.of(MobEffects.WEAKNESS), 0);
        body("shadow", "Small, silent and quick.",
                mod("scale", Attributes.SCALE, MULT, -0.1), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1));
        passive("shadow", "Stealth: sneaking makes you invisible with Speed II, and your hits Blind targets for 2 seconds.");
        ability("shadow", "Shadow Step: teleport up to 12 blocks forward and turn invisible with Speed III for 6 seconds.", 20, (p, server) -> {
            blink(p, 12);
            fx(p, MobEffects.INVISIBILITY, 6, 0);
            fx(p, MobEffects.SPEED, 6, 2);
        });
        ultimate("shadow", "Eclipse: everything within 15 blocks is plunged into Darkness, Blindness and Slowness II for 8 seconds, and you turn invisible with Speed IV, Strength II and Night Vision for 12 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.DARKNESS, 8, 0);
                fx(e, MobEffects.BLINDNESS, 8, 0);
                fx(e, MobEffects.SLOWNESS, 8, 1);
            }
            fx(p, MobEffects.INVISIBILITY, 12, 0);
            fx(p, MobEffects.SPEED, 12, 3);
            fx(p, MobEffects.STRENGTH, 12, 1);
            fx(p, MobEffects.NIGHT_VISION, 12, 0);
        });

        // ========================================================= GAMBLER
        add("Gambler", "Fortune's favorite: you're lucky and quick, and a fifth of your kills drop bonus loot.",
                List.of(MobEffects.LUCK, MobEffects.SPEED), 1,
                "Poker nights make you starving.", List.of(MobEffects.HUNGER), 1);
        body("gambler", "Lucky and loaded.",
                mod("luck", Attributes.LUCK, ADD, 2), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.05));
        passive("gambler", "High Roller: every so often a random good or bad effect hits you, and 20% of your kills give bonus loot.");
        ability("gambler", "Coin Flip: heads gives you Strength III, Speed III and Regeneration II for 10 seconds, tails gives you Weakness, Slowness and Hunger for 6 seconds.", 30, (p, server) -> {
            if (random.nextBoolean()) {
                fx(p, MobEffects.STRENGTH, 10, 2);
                fx(p, MobEffects.SPEED, 10, 2);
                fx(p, MobEffects.REGENERATION, 10, 1);
                p.sendSystemMessage(Component.literal("\u00a76Heads! \u00a77You win big."));
            } else {
                fx(p, MobEffects.WEAKNESS, 6, 0);
                fx(p, MobEffects.SLOWNESS, 6, 0);
                fx(p, MobEffects.HUNGER, 6, 0);
                p.sendSystemMessage(Component.literal("\u00a7cTails! \u00a77The house wins."));
            }
        });
        ultimate("gambler", "All In: roll the dice! One third JACKPOT (full heal, Strength IV, Speed IV, Resistance III and 3 loot items), one third a decent win (Strength II, Speed II and a loot item), one third a BUST (Weakness II, Slowness II and Hunger III for 10 seconds).", 300, (p, server) -> {
            int roll = random.nextInt(3);
            if (roll == 0) {
                p.setHealth(p.getMaxHealth());
                fx(p, MobEffects.STRENGTH, 20, 3);
                fx(p, MobEffects.SPEED, 20, 3);
                fx(p, MobEffects.RESISTANCE, 20, 2);
                for (int i = 0; i < 3; i++) giveItem(p, randomLoot());
                p.sendSystemMessage(Component.literal("\u00a76\u00a7lJACKPOT! \u00a7r\u00a77Full health, huge buffs and 3 loot items!"));
            } else if (roll == 1) {
                fx(p, MobEffects.STRENGTH, 15, 1);
                fx(p, MobEffects.SPEED, 15, 1);
                giveItem(p, randomLoot());
                p.sendSystemMessage(Component.literal("\u00a7eA decent win. \u00a77Some buffs and a loot item."));
            } else {
                fx(p, MobEffects.WEAKNESS, 10, 1);
                fx(p, MobEffects.SLOWNESS, 10, 1);
                fx(p, MobEffects.HUNGER, 10, 2);
                p.sendSystemMessage(Component.literal("\u00a7c\u00a7lBUST! \u00a7r\u00a77You lost it all."));
            }
        });

        // ========================================================= SANDMAN
        add("Sandman", "Master of the desert: fast, fireproof, and your hits blind enemies.",
                List.of(MobEffects.SPEED, MobEffects.FIRE_RESISTANCE), 0,
                "Sand slips through your fingers: you dig slowly.", List.of(MobEffects.MINING_FATIGUE), 0);
        body("sandman", "Dusty and quick, with sure footing on dunes.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1), mod("step", Attributes.STEP_HEIGHT, ADD, 0.5),
                mod("health", Attributes.MAX_HEALTH, ADD, 2));
        passive("sandman", "Sand in the Eyes: your hits Blind targets for 2 seconds. Water turns you to mud (Weakness II and Slowness II).");
        ability("sandman", "Sandstorm: everything within 10 blocks is Blinded and Slowed III for 5 seconds, and you get Speed IV and Resistance for 6 seconds. Natural dirt and stone within 8 blocks of the surface turns to sand.", 30, (p, server) -> {
            desertify((ServerLevel) p.level(), p.position(), 8.0);
            for (LivingEntity e : nearby(p, 10.0)) {
                fx(e, MobEffects.BLINDNESS, 5, 0);
                fx(e, MobEffects.SLOWNESS, 5, 2);
            }
            fx(p, MobEffects.SPEED, 6, 3);
            fx(p, MobEffects.RESISTANCE, 6, 0);
        });
        ultimate("sandman", "Desert Collapse: everything within 15 blocks is Blinded, Slowed IV, Weakened and Mining Fatigued for 8 seconds, and you get Speed III, Resistance III and Strength II for 15 seconds. Natural dirt and stone within 15 blocks of the surface turns to sand.", 300, (p, server) -> {
            desertify((ServerLevel) p.level(), p.position(), 15.0);
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.BLINDNESS, 8, 0);
                fx(e, MobEffects.SLOWNESS, 8, 3);
                fx(e, MobEffects.WEAKNESS, 8, 0);
                fx(e, MobEffects.MINING_FATIGUE, 8, 1);
            }
            fx(p, MobEffects.SPEED, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 2);
            fx(p, MobEffects.STRENGTH, 15, 1);
        });

        // ========================================================= GRAVITY
        add("Gravity", "You bend gravity: you float down softly, jump high, and your hits lift enemies off the ground.",
                List.of(MobEffects.SLOW_FALLING, MobEffects.JUMP_BOOST), 0,
                "Weightless hands have a weak grip: your punches are weak.", List.of(MobEffects.WEAKNESS), 0);
        body("gravity", "Weightless: floaty jumps and soft landings.",
                mod("gravity", Attributes.GRAVITY, MULT, -0.3), mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.3),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 10));
        passive("gravity", "Lift: your hits make targets float for 1 second.");
        ability("gravity", "Gravity Well: everything within 8 blocks floats up (Levitation for 3 seconds) and is Slowed for 5 seconds, and you get Jump Boost III and Slow Falling for 10 seconds.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 8.0)) {
                fx(e, MobEffects.LEVITATION, 3, 0);
                fx(e, MobEffects.SLOWNESS, 5, 1);
            }
            fx(p, MobEffects.JUMP_BOOST, 10, 2);
            fx(p, MobEffects.SLOW_FALLING, 10, 0);
        });
        ultimate("gravity", "Singularity: everything within 15 blocks is lifted (Levitation for 3 seconds) then crushed with Slowness VI, Weakness III and Mining Fatigue III for 8 seconds, and you get Resistance IV, Strength II and Slow Falling for 12 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.LEVITATION, 3, 0);
                fx(e, MobEffects.SLOWNESS, 8, 5);
                fx(e, MobEffects.WEAKNESS, 8, 2);
                fx(e, MobEffects.MINING_FATIGUE, 8, 2);
            }
            fx(p, MobEffects.RESISTANCE, 12, 3);
            fx(p, MobEffects.STRENGTH, 12, 1);
            fx(p, MobEffects.SLOW_FALLING, 12, 0);
        });

        // ========================================================= HUNTER
        add("Hunter", "Nothing escapes you: you see in the dark, you're fast, and everything within 20 blocks glows so you can track it.",
                List.of(MobEffects.NIGHT_VISION, MobEffects.SPEED), 0,
                "Always on the hunt: you're constantly hungry.", List.of(MobEffects.HUNGER), 0);
        body("hunter", "Lean and keen-eyed: you strike from farther away.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15), mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1));
        passive("hunter", "Tracker: everything within 20 blocks glows, your hits give you Speed II for 3 seconds, and every kill heals you 2 hearts.");
        ability("hunter", "Hunter's Mark: everything within 16 blocks glows and is Slowed for 8 seconds, and you get Speed III and Strength II for 8 seconds.", 30, (p, server) -> {
            for (LivingEntity e : nearby(p, 16.0)) {
                fx(e, MobEffects.GLOWING, 8, 0);
                fx(e, MobEffects.SLOWNESS, 8, 0);
            }
            fx(p, MobEffects.SPEED, 8, 2);
            fx(p, MobEffects.STRENGTH, 8, 1);
        });
        ultimate("hunter", "Apex Predator: you get Speed V, Strength IV, Resistance II, Regeneration III and Night Vision for 15 seconds, and everything within 20 blocks glows and is Weakened for 10 seconds.", 300, (p, server) -> {
            fx(p, MobEffects.SPEED, 15, 4);
            fx(p, MobEffects.STRENGTH, 15, 3);
            fx(p, MobEffects.RESISTANCE, 15, 1);
            fx(p, MobEffects.REGENERATION, 15, 2);
            fx(p, MobEffects.NIGHT_VISION, 15, 0);
            for (LivingEntity e : nearby(p, 20.0)) {
                fx(e, MobEffects.GLOWING, 10, 0);
                fx(e, MobEffects.WEAKNESS, 10, 0);
            }
        });

        // ============================================== SPECIAL: TIMELORD
        // Rare 2% roll, or an operator can /power set <player> timelord
        add("Timelord", "SPECIAL: Master of time. You're fast, hasty and heal constantly. You can REWIND time, and a deadly hit rewinds you 10 seconds into the past (once every 4 minutes).",
                List.of(MobEffects.SPEED, MobEffects.HASTE, MobEffects.REGENERATION), 1,
                "Time takes its toll: you're weak and always a little hungry.", List.of(MobEffects.WEAKNESS, MobEffects.HUNGER), 0);
        body("timelord", "Lanky and quick: everything you do is faster.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15), mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1.0),
                mod("health", Attributes.MAX_HEALTH, ADD, 4), mod("scale", Attributes.SCALE, MULT, 0.05));
        passive("timelord", "Temporal Shield: a deadly hit rewinds time 10 seconds, restoring your position and full health (once every 4 minutes). Taking damage gives you Speed IV for 3 seconds, and your hits slow targets' time (Slowness II and Weakness for 4 seconds).");
        ability("timelord", "Mandom: turn the hands of your watch and time rewinds 6 seconds for every player on the server and every creature within 48 blocks. Positions and health go back.", 12, (p, server) -> mandom(p));
        ultimate("timelord", "Quick Draw: a duel shot at whoever is in your crosshair within 30 blocks, dealing 8 hearts of magic damage.", 120, (p, server) -> quickDraw(p));
    }

    // ------------------------------------------------------------------ gojo

    private void registerGojo() {
        add("Gojo", "EPIC: The Strongest: Six Eyes (night vision), speed and toughness. Infinity means arrows can never touch you. You throw Blue and Red, and Hollow Purple erases everything in a line.",
                List.of(MobEffects.NIGHT_VISION, MobEffects.SPEED, MobEffects.RESISTANCE), 0,
                "Cursed energy burns calories: you're always starving, and you can't be bothered to mine.",
                List.of(MobEffects.HUNGER, MobEffects.MINING_FATIGUE), 0);
        body("gojo", "Tall and unreal: quick, long-reaching and sturdy.",
                mod("scale", Attributes.SCALE, MULT, 0.1), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1.5), mod("health", Attributes.MAX_HEALTH, ADD, 4));
        passive("gojo", "Infinity: arrows (and spectral arrows) can never hit you.");
        ability("gojo", "Blue: pulls everything within 14 blocks to you, hurts it (Instant Damage) and Slows it for 3 seconds. If it kills a player, that player respawns in the NETHER. Use /ability red for Red: fires a red orb up to 24 blocks forward that lifts the blocks around it into the air (they drop back after a few seconds) and blasts anything it touches. The orb hangs in the air for about 5 seconds: use Blue (/ability) while it is there and Blue and Red collide in a huge explosion that tears a big hole in the world (Red has its own cooldown).",
                25, (p, server) -> blueBlast(p, server));
        ultimate("gojo", "Hollow Purple: hold still for about 3 seconds while Blue and Red circle each other and merge into a purple sphere. It then flies up to 48 blocks where you are looking and ERASES every block and everything in its path (Instant Damage II, Wither II for 6 seconds, Slowness V, Weakness III, Blindness and Nausea for 8 seconds and Mining Fatigue III for 10 seconds), ending in one huge blast. The strain leaves you drained (Slowness II and Weakness II for 6 seconds).",
                600, (p, server) -> hollowPurple(p));
    }

    // ---- Gojo: the Red orb, and Blue + Red colliding

    private static final class RedShot {
        Vec3 pos;
        final Vec3 dir;
        boolean alive = true;
        boolean moving = true;
        final Set<UUID> hit = new HashSet<>();
        final List<BlockPos> lifted = new ArrayList<>();
        final List<net.minecraft.world.level.block.state.BlockState> states = new ArrayList<>();

        RedShot(Vec3 pos, Vec3 dir) {
            this.pos = pos;
            this.dir = dir;
        }
    }

    /** Each Gojo's current Red orb (alive while it is flying or hanging in the air). */
    private final Map<UUID, RedShot> redShots = new HashMap<>();

    private static List<LivingEntity> livingNear(ServerLevel level, Vec3 c, double r) {
        List<LivingEntity> list = new ArrayList<>();
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class,
                new net.minecraft.world.phys.AABB(c.x - r, c.y - r, c.z - r, c.x + r, c.y + r, c.z + r))) {
            if (e.distanceToSqr(c) <= r * r) list.add(e);
        }
        return list;
    }

    /** Puts lifted blocks back. Blocks inside skipRadius of skipCenter are left gone (the explosion took them). */
    private void restoreLifted(ServerLevel level, RedShot red, Vec3 skipCenter, double skipRadius) {
        for (int i = 0; i < red.lifted.size(); i++) {
            BlockPos bp = red.lifted.get(i);
            net.minecraft.world.level.block.state.BlockState st = red.states.get(i);
            if (skipCenter != null && bp.distToCenterSqr(skipCenter.x, skipCenter.y, skipCenter.z) <= skipRadius * skipRadius) continue;
            if (!level.getBlockState(bp).isAir()) continue;
            boolean occupied = !level.getEntitiesOfClass(LivingEntity.class, new net.minecraft.world.phys.AABB(bp)).isEmpty();
            if (occupied) {
                net.minecraft.world.level.block.Block.dropResources(st, level, bp);
            } else {
                level.setBlock(bp, st, 3);
            }
        }
        red.lifted.clear();
        red.states.clear();
    }

    /** Red: a red orb flies forward, lifts the blocks around it and blasts whatever it touches. */
    private void fireRed(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        Vec3 dir = p.getLookAngle().normalize();
        RedShot shot = new RedShot(p.getEyePosition().add(dir.scale(1.5)), dir);
        RedShot old = redShots.put(p.getUUID(), shot);
        if (old != null) {
            old.alive = false;
            restoreLifted(level, old, null, 0.0);
        }
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.GHAST_SHOOT, 1.5F, 0.7F);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.LIGHTNING_BOLT_IMPACT, 1.0F, 0.9F);
        burst(level, ParticleTypes.EXPLOSION, shot.pos.x, shot.pos.y, shot.pos.z, 2, 0.4, 0.0);
        p.sendSystemMessage(Component.literal(
                "\u00a7c\u00a7lCursed Technique Reversal: Red! \u00a7r\u00a77Use /ability now to fire Blue into it."));
        animate(101, tick -> {
            try {
                redStep(p, level, shot, tick);
            } catch (RuntimeException ex) {
                shot.alive = false;
                restoreLifted(level, shot, null, 0.0);
                throw ex;
            }
        });
    }

    private void redStep(ServerPlayer p, ServerLevel level, RedShot shot, int tick) {
        if (tick >= 100) {
            if (shot.alive) {
                shot.alive = false;
                burst(level, ParticleTypes.FLAME, shot.pos.x, shot.pos.y, shot.pos.z, 30, 0.8, 0.1);
                sound(level, shot.pos.x, shot.pos.y, shot.pos.z, SoundEvents.FIRECHARGE_USE, 1.0F, 0.6F);
            }
            restoreLifted(level, shot, null, 0.0);
            if (redShots.get(p.getUUID()) == shot) redShots.remove(p.getUUID());
            return;
        }
        if (!shot.alive) return;

        boolean flying = shot.moving && tick < 40;
        if (flying) {
            Vec3 next = shot.pos.add(shot.dir.scale(0.6));
            BlockPos nb = BlockPos.containing(next);
            net.minecraft.world.level.block.state.BlockState ns = level.getBlockState(nb);
            if (!ns.isAir() && ns.getFluidState().isEmpty() && !canChange(level, nb, 10.0F)) {
                shot.moving = false;
                flying = false;
                burst(level, ParticleTypes.EXPLOSION, shot.pos.x, shot.pos.y, shot.pos.z, 2, 0.5, 0.0);
                sound(level, shot.pos.x, shot.pos.y, shot.pos.z, SoundEvents.LIGHTNING_BOLT_IMPACT, 1.0F, 1.2F);
            } else {
                shot.pos = next;
            }
        }

        Vec3 c = shot.pos;
        burst(level, ParticleTypes.FLAME, c.x, c.y, c.z, 8, 0.35, 0.02);
        burst(level, ParticleTypes.CRIMSON_SPORE, c.x, c.y, c.z, 10, 0.5, 0.05);
        burst(level, ParticleTypes.CRIT, c.x, c.y, c.z, 4, 0.4, 0.3);
        ring(level, ParticleTypes.FLAME, c.x, c.y, c.z, 0.9, 12);

        if (flying) {
            if (tick % 4 == 0) sound(level, c.x, c.y, c.z, SoundEvents.BLAZE_SHOOT, 0.5F, 0.6F);
            // Lift the blocks around the orb (they come back later).
            if (WORLD_EFFECTS) {
                BlockPos cb = BlockPos.containing(c);
                for (int dx = -3; dx <= 3; dx++) {
                    for (int dy = -3; dy <= 3; dy++) {
                        for (int dz = -3; dz <= 3; dz++) {
                            if (dx * dx + dy * dy + dz * dz > 9) continue;
                            BlockPos bp = cb.offset(dx, dy, dz);
                            if (shot.lifted.size() >= 1500 || !canChange(level, bp, 10.0F)) continue;
                            if (bp.distToCenterSqr(p.getX(), p.getY(), p.getZ()) < 6.25) continue; // keep the floor under Gojo
                            shot.lifted.add(bp);
                            shot.states.add(level.getBlockState(bp));
                            level.setBlock(bp, Blocks.AIR.defaultBlockState(), 2);
                        }
                    }
                }
            }
            // Blast whatever it touches, once each.
            for (LivingEntity e : livingNear(level, c, 3.0)) {
                if (e == p || isFriend(p, e) || !shot.hit.add(e.getUUID())) continue;
                e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 0));
                fx(e, MobEffects.WEAKNESS, 5, 1);
                shove(level, e, shot.dir, 8.0);
            }
        }

        // The lifted blocks hover above where they were, as flying chunks.
        int n = Math.min(40, shot.lifted.size());
        for (int i = 0; i < n; i++) {
            int idx = random.nextInt(shot.lifted.size());
            BlockPos bp = shot.lifted.get(idx);
            double up = 0.6 + 1.5 * Math.min(1.0, tick / 20.0) + Math.sin((tick + idx) * 0.3) * 0.2;
            level.sendParticles(new net.minecraft.core.particles.BlockParticleOption(ParticleTypes.BLOCK, shot.states.get(idx)),
                    bp.getX() + 0.5, bp.getY() + up, bp.getZ() + 0.5, 1, 0.15, 0.15, 0.15, 0.0);
        }
    }

    /** Blue is fired into a hanging Red: they collide and blow a huge hole. */
    private void redBlueCollision(ServerPlayer p, RedShot red) {
        ServerLevel level = (ServerLevel) p.level();
        Vec3 at = red.pos;
        double radius = 8.0;
        red.alive = false;
        restoreLifted(level, red, at, radius - 0.5);
        line(level, ParticleTypes.SOUL_FIRE_FLAME, p.getEyePosition(), at, 0.4);
        sound(level, at.x, at.y, at.z, SoundEvents.WARDEN_SONIC_BOOM, 2.0F, 0.6F);
        sound(level, at.x, at.y, at.z, SoundEvents.LIGHTNING_BOLT_THUNDER, 2.0F, 0.7F);
        sound(level, at.x, at.y, at.z, SoundEvents.ENDER_DRAGON_GROWL, 1.5F, 0.8F);
        burst(level, ParticleTypes.EXPLOSION, at.x, at.y, at.z, 14, 3.0, 0.0);
        burst(level, ParticleTypes.WITCH, at.x, at.y, at.z, 80, 2.0, 0.4);
        animate(16, tick -> {
            double r = 16.0 * (tick + 1) / 16.0;
            ring(level, ParticleTypes.WITCH, at.x, at.y, at.z, r, 60);
            ring(level, ParticleTypes.PORTAL, at.x, at.y + 1.0, at.z, r * 0.7, 40);
        });
        blastBlocks(level, at, radius, 100.0F, false, Integer.MIN_VALUE);
        for (LivingEntity e : livingNear(level, at, 14.0)) {
            if (e == p || isFriend(p, e)) continue;
            e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 1));
            fx(e, MobEffects.WEAKNESS, 6, 1);
            fx(e, MobEffects.SLOWNESS, 4, 1);
            Vec3 d = e.position().subtract(at);
            double len = d.length();
            shove(level, e, len < 0.01 ? new Vec3(0.0, 1.0, 0.0) : d.scale(1.0 / len), 8.0);
        }
        ((ServerLevel) p.level()).getServer().getPlayerList().broadcastSystemMessage(Component.literal(
                "\u00a75\u00a7lRED AND BLUE COLLIDE! \u00a7r\u00a7e" + p.getName().getString()
                        + " \u00a77tore a hole in the world!"), false);
    }

    /** Blue: pull everything in, hurt it, and mark players so a death from it sends them to the Nether. */
    private void blueBlast(ServerPlayer p, MinecraftServer server) {
        RedShot red = redShots.get(p.getUUID());
        if (red != null && red.alive) {
            redBlueCollision(p, red);
            return;
        }
        ServerLevel level = (ServerLevel) p.level();
        long now = System.currentTimeMillis();
        int count = 0;
        blueFx(p);
        for (LivingEntity e : nearby(p, 14.0)) {
            if (e.distanceToSqr(p) > 14.0 * 14.0) continue;
            pullToward(level, e, p);
            e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 0));
            fx(e, MobEffects.SLOWNESS, 3, 3);
            if (e instanceof ServerPlayer) blueMarks.put(e.getUUID(), now + 8000L);
            count++;
        }
        if (count == 0) p.sendSystemMessage(Component.literal("\u00a77Nothing in range for Blue."));
        else p.sendSystemMessage(Component.literal("\u00a79\u00a7lCursed Technique Lapse: Blue!"));
    }

    /** Red: fires a red orb (see fireRed). */
    private void redBlast(ServerPlayer p) {
        fireRed(p);
    }

    // ------------------------------------------------------- domain expansion

    private static final double VOID_RADIUS = 16.0;     // Gojo: a closed barrier
    private static final double SHRINE_RADIUS = 24.0;   // Sukuna: open, no barrier
    private static final double CLASH_DISTANCE = 24.0;
    private static final int WINDUP_TICKS = 40;         // 2 seconds of hand signs
    private static final int DOMAIN_TICKS = 200;        // 10 seconds
    private static final int CLASH_TICKS = 100;         // 5 seconds
    private static final int SIMPLE_DOMAIN_SECONDS = 4;
    private static final long BURNOUT_MILLIS = 15_000L;
    private static final float SHRINE_DAMAGE = 3.0F;    // per second

    private static final class Domain {
        final String powerId;
        final ServerLevel level;
        final Vec3 center;
        int windup = WINDUP_TICKS;
        int ticksLeft = DOMAIN_TICKS;
        int clashLeft = 0;
        int age = 0;
        UUID rival; // set while two domains are clashing
        /** Unlimited Void: where each victim is frozen. */
        final Map<UUID, Vec3> held = new HashMap<>();
        /** Simple Domain: seconds each player has used, and who is protected right now. */
        final Map<UUID, Integer> simpleUsed = new HashMap<>();
        final Set<UUID> guarding = new HashSet<>();

        Domain(String powerId, ServerLevel level, Vec3 center) {
            this.powerId = powerId;
            this.level = level;
            this.center = center;
        }

        boolean isVoid() {
            return powerId.equals("gojo");
        }

        double radius() {
            return isVoid() ? VOID_RADIUS : SHRINE_RADIUS;
        }

        String title() {
            return isVoid() ? "Unlimited Void" : "Malevolent Shrine";
        }
    }

    private final Map<UUID, Domain> domains = new HashMap<>();
    private final Map<UUID, Long> domainNextUse = new HashMap<>();
    /** After a domain ends, the caster's technique is burned out for a while. */
    private final Map<UUID, Long> burnoutUntil = new HashMap<>();

    private boolean burnedOut(ServerPlayer p) {
        if (heldByTimeStop(p)) return true; // frozen players can't use powers
        long left = burnoutUntil.getOrDefault(p.getUUID(), 0L) - System.currentTimeMillis();
        if (left <= 0) return false;
        p.sendSystemMessage(Component.literal(
                "\u00a7cYour technique is burned out for " + (left + 999) / 1000 + " more seconds."));
        denyFx(p);
        return true;
    }

    private int useDomain(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        if (heldByTimeStop(p)) return 0;
        String id = powerIdOf(p);
        if (id.equals("sukuna")) return useUltimate(ctx);
        if (!id.equals("gojo")) {
            ctx.getSource().sendFailure(Component.literal("Your power has no domain."));
            return 0;
        }
        long now = System.currentTimeMillis();
        long ready = domainNextUse.getOrDefault(p.getUUID(), 0L);
        if (now < ready) {
            long left = (ready - now + 999) / 1000;
            ctx.getSource().sendFailure(Component.literal(
                    "Domain ready in " + (left / 60) + "m " + (left % 60) + "s."));
            denyFx(p);
            return 0;
        }
        domainNextUse.put(p.getUUID(), now + cooldownMillis(p, 600));
        MinecraftServer server = ctx.getSource().getServer();
        withFx("gojo", true, this::openDomain).run(p, server);
        return 1;
    }

    private void openDomain(ServerPlayer p, MinecraftServer server) {
        Domain d = new Domain(powerIdOf(p), (ServerLevel) p.level(), p.position());
        domains.put(p.getUUID(), d);
        for (ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other.level() != d.level || other.distanceToSqr(p) > 48.0 * 48.0) continue;
            domainTitle(other, "\u00a75\u00a7lDOMAIN EXPANSION", "\u00a7d" + d.title());
            if (other != p) other.sendSystemMessage(Component.literal(
                    "\u00a7bSneak to use Simple Domain and block the sure-hit!"));
        }
        sound(d.level, d.center.x, d.center.y, d.center.z, SoundEvents.BEACON_ACTIVATE, 2.0F, 0.5F);
    }

    private static void domainTitle(ServerPlayer p, String title, String subtitle) {
        p.connection.send(new ClientboundSetTitlesAnimationPacket(5, 30, 10));
        p.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(subtitle)));
        p.connection.send(new ClientboundSetTitleTextPacket(Component.literal(title)));
    }

    /** The wind-up is over: the barrier forms, and a clash starts if another domain is close. */
    private void expandDomain(UUID ownerId, ServerPlayer owner, Domain mine, MinecraftServer server) {
        broadcast(server, "\u00a75\u00a7lDOMAIN EXPANSION! \u00a7r\u00a7e" + owner.getName().getString()
                + "\u00a77: \u00a7d" + mine.title());
        expandFx(mine);
        if (!mine.isVoid()) {
            blastBlocks(mine.level, mine.center, 12.0, 4.0F, false, BlockPos.containing(mine.center).getY());
        }
        for (Map.Entry<UUID, Domain> other : domains.entrySet()) {
            Domain theirs = other.getValue();
            if (other.getKey().equals(ownerId) || theirs.windup > 0 || theirs.rival != null) continue;
            if (theirs.level != mine.level
                    || theirs.center.distanceToSqr(mine.center) > CLASH_DISTANCE * CLASH_DISTANCE) continue;
            mine.rival = other.getKey();
            theirs.rival = ownerId;
            mine.clashLeft = CLASH_TICKS;
            theirs.clashLeft = CLASH_TICKS;
            mine.held.clear();
            theirs.held.clear();
            broadcast(server, "\u00a7c\u00a7lDOMAIN CLASH! \u00a7r\u00a7d" + mine.title()
                    + " \u00a77vs \u00a7d" + theirs.title());
            sound(mine.level, mine.center.x, mine.center.y, mine.center.z, SoundEvents.WARDEN_SONIC_BOOM, 2.0F, 0.6F);
            break;
        }
    }

    private static void broadcast(MinecraftServer server, String text) {
        server.getPlayerList().broadcastSystemMessage(Component.literal(text), false);
    }

    /** A domain collapses if its owner leaves, dies, changes dimension or changes power. */
    private boolean domainHolds(ServerPlayer owner, Domain d) {
        return owner != null && owner.isAlive() && owner.level() == d.level && powerIdOf(owner).equals(d.powerId);
    }

    /** Removes a domain: shatter animation, Void's lingering stun and the caster's burnout. */
    private void endDomain(UUID ownerId, Domain d) {
        domains.remove(ownerId);
        if (d.windup > 0) return;
        shatterFx(d);
        burnoutUntil.put(ownerId, System.currentTimeMillis() + BURNOUT_MILLIS);
        for (LivingEntity e : livingNear(d.level, d.center, d.radius())) {
            if (!d.held.containsKey(e.getUUID())) continue;
            fx(e, MobEffects.SLOWNESS, 5, 3);
            fx(e, MobEffects.NAUSEA, 8, 0);
        }
    }

    private void tickDomains(MinecraftServer server) {
        if (domains.isEmpty()) return;
        for (UUID id : new ArrayList<>(domains.keySet())) {
            Domain d = domains.get(id);
            if (d == null) continue; // already removed by a clash this tick
            d.age++;
            ServerPlayer owner = server.getPlayerList().getPlayer(id);
            if (!domainHolds(owner, d)) {
                endDomain(id, d);
                Domain rival = d.rival == null ? null : domains.get(d.rival);
                if (rival != null) {
                    rival.rival = null;
                    rival.ticksLeft = DOMAIN_TICKS;
                    broadcast(server, "\u00a7d" + rival.title() + " \u00a77wins the clash!");
                }
                continue;
            }
            if (d.windup > 0) {
                chargeFx(owner, d);
                if (--d.windup == 0) expandDomain(id, owner, d, server);
                continue;
            }
            drawDomain(d);
            if (d.rival != null) {
                clashFx(d, domains.get(d.rival));
                if (--d.clashLeft <= 0) resolveClash(server, id, d.rival);
                continue;
            }
            if (d.ticksLeft % 20 == 0) domainPulse(owner, d);
            if (d.isVoid() && d.ticksLeft % 4 == 0) holdVictims(d);
            if (--d.ticksLeft <= 0) endDomain(id, d);
        }
    }

    /** Once a second: the sure-hit lands on everyone inside who isn't guarding. */
    private void domainPulse(ServerPlayer owner, Domain d) {
        d.guarding.clear();
        for (LivingEntity e : livingNear(d.level, d.center, d.radius())) {
            if (e == owner || e.isSpectator() || isFriend(owner, e)) continue;
            if (useSimpleDomain(d, e)) continue;
            Vec3 m = mid(e);
            if (d.isVoid()) {
                // Infinite information: the mind stops.
                d.held.putIfAbsent(e.getUUID(), e.position());
                fx(e, MobEffects.SLOWNESS, 3, 6);
                fx(e, MobEffects.WEAKNESS, 3, 4);
                fx(e, MobEffects.MINING_FATIGUE, 3, 3);
                fx(e, MobEffects.DARKNESS, 3, 0);
                burst(d.level, ParticleTypes.ENCHANT, m.x, m.y + 1.0, m.z, 20, 0.3, 0.8);
            } else {
                // Real damage credited to Sukuna: hurts undead too, and kills give XP.
                e.hurtServer(d.level, d.level.damageSources().indirectMagic(owner, owner), SHRINE_DAMAGE);
                burst(d.level, ParticleTypes.SWEEP_ATTACK, m.x, m.y, m.z, 3, 0.4, 0.0);
                burst(d.level, ParticleTypes.DAMAGE_INDICATOR, m.x, m.y, m.z, 4, 0.3, 0.1);
                sound(d.level, m.x, m.y, m.z, SoundEvents.PLAYER_ATTACK_SWEEP, 0.7F, 0.8F);
            }
        }
        if (!d.isVoid()) {
            fx(owner, MobEffects.STRENGTH, 3, 2);
            fx(owner, MobEffects.SPEED, 3, 2);
            fx(owner, MobEffects.RESISTANCE, 3, 1);
        }
    }

    /** Simple Domain: a sneaking player blocks the sure-hit for a few seconds per domain. */
    private boolean useSimpleDomain(Domain d, LivingEntity e) {
        if (!(e instanceof ServerPlayer sp) || !sp.isShiftKeyDown()) return false;
        int used = d.simpleUsed.getOrDefault(sp.getUUID(), 0);
        if (used >= SIMPLE_DOMAIN_SECONDS) return false;
        d.simpleUsed.put(sp.getUUID(), used + 1);
        d.guarding.add(sp.getUUID());
        d.held.remove(sp.getUUID());
        ring(d.level, ParticleTypes.END_ROD, sp.getX(), sp.getY() + 0.1, sp.getZ(), 1.5, 30);
        ring(d.level, ParticleTypes.ELECTRIC_SPARK, sp.getX(), sp.getY() + 1.0, sp.getZ(), 1.2, 20);
        sp.sendSystemMessage(Component.literal("\u00a7bSimple Domain! \u00a77"
                + (SIMPLE_DOMAIN_SECONDS - used - 1) + " seconds left."));
        return true;
    }

    /** Unlimited Void keeps its victims frozen where they stood. */
    private void holdVictims(Domain d) {
        for (LivingEntity e : livingNear(d.level, d.center, d.radius() + 16.0)) {
            Vec3 spot = d.held.get(e.getUUID());
            if (spot == null || !e.isAlive() || d.guarding.contains(e.getUUID())) continue;
            if (e.position().distanceToSqr(spot) < 0.25) continue;
            e.teleportTo(d.level, spot.x, spot.y, spot.z, Set.of(), e.getYRot(), e.getXRot(), true);
        }
    }

    // ---- domain animations

    /** Hand signs: energy spirals into the caster and a seal forms underfoot. */
    private void chargeFx(ServerPlayer owner, Domain d) {
        ParticleOptions type = d.isVoid() ? ParticleTypes.SOUL_FIRE_FLAME : ParticleTypes.FLAME;
        double f = d.windup / (double) WINDUP_TICKS;
        for (int arm = 0; arm < 6; arm++) {
            double a = d.age * 0.4 + arm * TAU / 6.0;
            double r = 0.5 + 5.0 * f;
            dot(d.level, type, owner.getX() + Math.cos(a) * r, owner.getY() + 1.0 + Math.sin(a * 2.0) * f,
                    owner.getZ() + Math.sin(a) * r);
        }
        ring(d.level, type, owner.getX(), owner.getY() + 0.1, owner.getZ(), 2.0 * (1.0 - f), 24);
        if (d.age % 10 == 0) {
            sound(d.level, owner.getX(), owner.getY(), owner.getZ(), SoundEvents.WARDEN_HEARTBEAT, 2.0F, 1.0F);
        }
    }

    /** A wall of particles races outward from the center. */
    private void expandFx(Domain d) {
        ParticleOptions type = d.isVoid() ? ParticleTypes.END_ROD : ParticleTypes.CRIMSON_SPORE;
        Vec3 c = d.center;
        sound(d.level, c.x, c.y, c.z, SoundEvents.END_PORTAL_SPAWN, 1.5F, 0.6F);
        sound(d.level, c.x, c.y, c.z, SoundEvents.LIGHTNING_BOLT_THUNDER, 2.0F, 0.5F);
        burst(d.level, ParticleTypes.EXPLOSION, c.x, c.y + 1.0, c.z, 8, 2.0, 0.0);
        animate(12, tick -> drawDome(d.level, type, c, d.radius() * (tick + 1) / 12.0));
    }

    private void drawDome(ServerLevel level, ParticleOptions type, Vec3 c, double radius) {
        for (int i = 0; i < 6; i++) {
            double angle = i * Math.PI / 12.0;
            ring(level, type, c.x, c.y + 0.2 + Math.sin(angle) * radius, c.z,
                    Math.cos(angle) * radius, 48 - i * 6);
        }
    }

    private void drawDomain(Domain d) {
        if (d.age % 4 != 0) return;
        if (d.isVoid()) drawVoid(d);
        else drawShrine(d);
    }

    /** Unlimited Void: a sealed dome full of stars and a spinning galaxy overhead. */
    private void drawVoid(Domain d) {
        Vec3 c = d.center;
        drawDome(d.level, ParticleTypes.END_ROD, c, d.radius());
        for (int i = 0; i < 60; i++) {
            double a = random.nextDouble() * TAU;
            double r = random.nextDouble() * d.radius() * 0.9;
            dot(d.level, i % 3 == 0 ? ParticleTypes.PORTAL : ParticleTypes.END_ROD,
                    c.x + Math.cos(a) * r, c.y + random.nextDouble() * 9.0, c.z + Math.sin(a) * r);
        }
        for (int arm = 0; arm < 3; arm++) {
            for (int i = 1; i <= 14; i++) {
                double a = d.age * 0.05 + arm * TAU / 3.0 + i * 0.3;
                dot(d.level, ParticleTypes.SOUL_FIRE_FLAME, c.x + Math.cos(a) * i * 0.6, c.y + 8.0,
                        c.z + Math.sin(a) * i * 0.6);
            }
        }
    }

    /** Malevolent Shrine: the shrine itself, a red boundary on the ground and slashes everywhere. */
    private void drawShrine(Domain d) {
        Vec3 c = d.center;
        ring(d.level, ParticleTypes.FLAME, c.x, c.y + 0.2, c.z, d.radius(), 90);
        // Four pillars.
        for (int x = -3; x <= 3; x += 6) {
            for (int z = -2; z <= 2; z += 4) {
                line(d.level, ParticleTypes.SMOKE, c.add(x, 0.0, z), c.add(x, 5.0, z), 0.5);
            }
        }
        // A two-tier roof.
        for (int tier = 0; tier < 2; tier++) {
            double y = 5.0 + tier * 2.0;
            double w = 5.0 - tier * 1.5;
            line(d.level, ParticleTypes.FLAME, c.add(-w, y, 0.0), c.add(0.0, y + 1.5, 0.0), 0.4);
            line(d.level, ParticleTypes.FLAME, c.add(0.0, y + 1.5, 0.0), c.add(w, y, 0.0), 0.4);
            line(d.level, ParticleTypes.CRIMSON_SPORE, c.add(-w, y, 0.0), c.add(w, y, 0.0), 0.4);
        }
        for (int i = 0; i < 8; i++) {
            double a = random.nextDouble() * TAU;
            double r = random.nextDouble() * d.radius();
            Vec3 at = c.add(Math.cos(a) * r, 0.5 + random.nextDouble() * 3.0, Math.sin(a) * r);
            Vec3 cut = new Vec3(random.nextDouble() - 0.5, random.nextDouble() - 0.5, random.nextDouble() - 0.5)
                    .scale(3.0);
            line(d.level, ParticleTypes.CRIT, at.subtract(cut), at.add(cut), 0.3);
        }
    }

    /** Two domains grinding against each other. */
    private void clashFx(Domain mine, Domain theirs) {
        if (theirs == null || mine.age % 3 != 0) return;
        Vec3 a = mine.center.add(0.0, 4.0, 0.0);
        Vec3 b = theirs.center.add(0.0, 4.0, 0.0);
        Vec3 mid = a.add(b).scale(0.5);
        line(mine.level, mine.isVoid() ? ParticleTypes.SOUL_FIRE_FLAME : ParticleTypes.FLAME, a, mid, 0.5);
        burst(mine.level, ParticleTypes.ELECTRIC_SPARK, mid.x, mid.y, mid.z, 25, 1.5, 0.5);
        if (mine.age % 15 == 0) {
            burst(mine.level, ParticleTypes.EXPLOSION, mid.x, mid.y, mid.z, 4, 2.0, 0.0);
            sound(mine.level, mid.x, mid.y, mid.z, SoundEvents.LIGHTNING_BOLT_IMPACT, 1.5F, 0.5F);
        }
    }

    /** The barrier breaks like glass. */
    private void shatterFx(Domain d) {
        Vec3 c = d.center;
        sound(d.level, c.x, c.y, c.z, SoundEvents.GLASS_BREAK, 2.0F, 0.5F);
        animate(15, tick -> {
            for (int i = 0; i < 50; i++) {
                double a = random.nextDouble() * TAU;
                double up = random.nextDouble() * Math.PI / 2.0;
                double r = d.radius() * Math.cos(up);
                dot(d.level, ParticleTypes.ENCHANTED_HIT, c.x + Math.cos(a) * r,
                        c.y + Math.sin(up) * d.radius() * (1.0 - tick / 15.0), c.z + Math.sin(a) * r);
            }
        });
    }

    /** Higher power level wins. A tie goes to whoever has more of their health left. */
    private void resolveClash(MinecraftServer server, UUID aId, UUID bId) {
        Domain a = domains.get(aId);
        Domain b = domains.get(bId);
        ServerPlayer pa = server.getPlayerList().getPlayer(aId);
        ServerPlayer pb = server.getPlayerList().getPlayer(bId);
        if (a == null || b == null || !domainHolds(pa, a) || !domainHolds(pb, b)) {
            if (a != null) a.rival = null;
            if (b != null) b.rival = null;
            return;
        }
        int score = Integer.compare(states.get(aId).level, states.get(bId).level);
        if (score == 0) score = Float.compare(pa.getHealth() / pa.getMaxHealth(), pb.getHealth() / pb.getMaxHealth());
        if (score == 0) score = random.nextBoolean() ? 1 : -1;

        ServerPlayer winner = score > 0 ? pa : pb;
        ServerPlayer loser = score > 0 ? pb : pa;
        Domain won = score > 0 ? a : b;
        endDomain(loser.getUUID(), score > 0 ? b : a);
        won.rival = null;
        won.ticksLeft = DOMAIN_TICKS;
        fx(loser, MobEffects.WEAKNESS, 10, 1);
        fx(loser, MobEffects.SLOWNESS, 10, 1);
        broadcast(server, "\u00a7e" + winner.getName().getString() + "\u00a77's \u00a7d" + won.title()
                + " \u00a77shattered \u00a7e" + loser.getName().getString() + "\u00a77's domain!");
    }

    // ------------------------------------------------------------ power levels

    private static int levelForXp(int xp) {
        int level = 1;
        for (int i = 0; i < LEVEL_XP.length; i++) {
            if (xp >= LEVEL_XP[i]) level = i + 1;
        }
        return level;
    }

    private void gainXp(ServerPlayer p, int amount) {
        State st = states.get(p.getUUID());
        if (st == null) return;
        int before = st.level;
        st.xp += amount;
        st.level = levelForXp(st.xp);
        dirty = true;
        if (st.level > before) {
            levelUpFx(p, st.level == LEVEL_XP.length);
            p.sendSystemMessage(Component.literal("\u00a76\u00a7lLEVEL UP! \u00a7r\u00a7eYour power is now level "
                    + st.level + " \u00a77(+1 heart, -10% cooldowns, stronger buffs at levels 3 and 5)"));
            if (st.level == LEVEL_XP.length) {
                MinecraftServer server = ((ServerLevel) p.level()).getServer();
                server.getPlayerList().broadcastSystemMessage(Component.literal(
                        "\u00a76\u00a7l" + p.getName().getString() + " \u00a7r\u00a7ehas reached MAX power level!"), false);
            }
        }
    }

    /** Dying costs you one level. */
    private void loseLevel(ServerPlayer p) {
        State st = states.get(p.getUUID());
        if (st == null || st.level <= 1) return;
        st.level--;
        st.xp = LEVEL_XP[st.level - 1];
        dirty = true;
        levelLossFx(p);
        p.sendSystemMessage(Component.literal("\u00a7c\u00a7lLEVEL LOST! \u00a7r\u00a77Dying drops your power to level " + st.level + "."));
    }

    /** Level bonuses: +1 heart, +0.5 attack and +3% speed per level above 1. */
    private void applyLevel(ServerPlayer p, State st) {
        int extra = st.level - 1;
        setLevelMod(p, "level_health", Attributes.MAX_HEALTH, ADD, 2.0 * extra);
        setLevelMod(p, "level_attack", Attributes.ATTACK_DAMAGE, ADD, 0.5 * extra);
        setLevelMod(p, "level_speed", Attributes.MOVEMENT_SPEED, MULT, 0.03 * extra);
    }

    private void setLevelMod(ServerPlayer p, String key, Holder<Attribute> attribute,
                             AttributeModifier.Operation op, double amount) {
        AttributeInstance inst = p.getAttribute(attribute);
        if (inst == null) return;
        Identifier id = Identifier.fromNamespaceAndPath("random_powers", key);
        AttributeModifier current = inst.getModifier(id);
        if (current != null && current.amount() == amount) return;
        if (current != null) inst.removeModifier(id);
        if (amount != 0.0) inst.addTransientModifier(new AttributeModifier(id, amount, op));
    }

    /** Level 3: your always-on buffs go up one level. Level 5: two levels. */
    private void applyLevelBoost(ServerPlayer p, Power power, State st) {
        int bonus = st.level >= 5 ? 2 : (st.level >= 3 ? 1 : 0);
        if (bonus == 0) return;
        for (Holder<MobEffect> effect : power.buffs()) {
            p.addEffect(new MobEffectInstance(effect, 20 * 20, power.buffAmp() + bonus, true, false));
        }
    }

    /** Ability cooldown in milliseconds: 10% shorter for every level above 1. */
    private long cooldownMillis(ServerPlayer p, int baseSeconds) {
        State st = states.get(p.getUUID());
        int level = st == null ? 1 : st.level;
        double multiplier = 1.0 - 0.1 * (level - 1);
        return Math.max(5L, Math.round(baseSeconds * multiplier)) * 1000L;
    }

    // ---------------------------------------------------------------- yandere

    private ServerPlayer darlingOf(ServerPlayer yandere) {
        UUID id = darlings.get(yandere.getUUID());
        if (id == null) return null;
        MinecraftServer server = ((ServerLevel) yandere.level()).getServer();
        return server.getPlayerList().getPlayer(id);
    }

    private static ServerPlayer nearestPlayer(ServerPlayer p, MinecraftServer server, double radius) {
        ServerPlayer best = null;
        double bestDist = radius * radius;
        for (ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other == p || other.level() != p.level()) continue;
            double d = other.distanceToSqr(p);
            if (d <= bestDist) {
                best = other;
                bestDist = d;
            }
        }
        return best;
    }

    /** Devotion: strong and fast near your Darling, weak and slow when they are far away. */
    private void yanderePassive(ServerPlayer p) {
        ServerPlayer darling = darlingOf(p);
        if (darling == null || darling == p) return;
        double dist = darling.level() == p.level() ? Math.sqrt(p.distanceToSqr(darling)) : Double.MAX_VALUE;
        if (dist <= 20.0) {
            fx(p, MobEffects.STRENGTH, 3, 1);
            fx(p, MobEffects.SPEED, 3, 1);
            fx(p, MobEffects.REGENERATION, 3, 0);
            fx(darling, MobEffects.RESISTANCE, 3, 0);
            if (random.nextInt(3) == 0) heartsAround(darling);
        } else if (dist > 40.0) {
            fx(p, MobEffects.WEAKNESS, 3, 0);
            fx(p, MobEffects.SLOWNESS, 3, 0);
        }
    }

    /** /ability: the nearest player becomes your Darling. */
    private void chooseDarling(ServerPlayer p, MinecraftServer server) {
        ServerPlayer target = nearestPlayer(p, server, 40.0);
        if (target == null) {
            p.sendSystemMessage(Component.literal("\u00a77Nobody close enough to obsess over..."));
            return;
        }
        darlings.put(p.getUUID(), target.getUUID());
        darlingFx(p, target);
        fx(target, MobEffects.GLOWING, 10, 0);
        fx(p, MobEffects.SPEED, 10, 2);
        target.sendSystemMessage(Component.literal("\u00a74\u00a7oYou feel someone watching you..."));
        p.sendSystemMessage(Component.literal("\u00a7d\u2665 \u00a7cYou fixated on \u00a7f"
                + target.getName().getString() + "\u00a7c. They're yours now."));
    }

    /** /ability tether: appear right beside your Darling. */
    private int useTether(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        if (burnedOut(p)) return 0;
        if (!powerIdOf(p).equals("yandere")) {
            ctx.getSource().sendFailure(Component.literal("Only the Yandere can do that."));
            return 0;
        }
        ServerPlayer darling = darlingOf(p);
        if (darling == null || darling == p || !darling.isAlive() || darling.isSpectator()) {
            ctx.getSource().sendFailure(Component.literal("You haven't chosen a Darling yet. Use /ability first."));
            return 0;
        }
        long now = System.currentTimeMillis();
        long ready = tetherNextUse.getOrDefault(p.getUUID(), 0L);
        if (now < ready) {
            long left = (ready - now + 999) / 1000;
            ctx.getSource().sendFailure(Component.literal("Tether ready in " + left + " seconds."));
            denyFx(p);
            return 0;
        }
        tetherNextUse.put(p.getUUID(), now + cooldownMillis(p, 60));
        ServerLevel tetherFrom = (ServerLevel) p.level();
        Vec3 tetherStart = p.position();
        p.teleportTo((ServerLevel) darling.level(), darling.getX(), darling.getY(), darling.getZ(),
                Set.of(), p.getYRot(), p.getXRot(), true);
        fx(darling, MobEffects.SLOWNESS, 2, 2);
        teleportFx(tetherFrom, tetherStart, p, "yandere");
        darlingFx(p, darling);
        darling.sendSystemMessage(Component.literal("\u00a74\u00a7oSomeone is standing right behind you..."));
        return 1;
    }

    /** Ultimate: Forever Mine. */
    private void foreverMine(ServerPlayer p, MinecraftServer server) {
        ServerPlayer target = darlingOf(p);
        if (target == null || target == p) target = nearestPlayer(p, server, 40.0);
        if (target == null) {
            p.sendSystemMessage(Component.literal("\u00a77There is nobody to love..."));
            return;
        }
        darlings.put(p.getUUID(), target.getUUID());
        p.teleportTo((ServerLevel) target.level(), target.getX() + 1.0, target.getY(), target.getZ(),
                Set.of(), p.getYRot(), p.getXRot(), true);
        fx(target, MobEffects.SLOWNESS, 8, 6);
        fx(target, MobEffects.BLINDNESS, 8, 0);
        fx(target, MobEffects.GLOWING, 8, 0);
        fx(target, MobEffects.WITHER, 8, 0);
        target.sendSystemMessage(Component.literal("\u00a74\u00a7lYou can't move... you can't look away... Forever mine."));
        for (LivingEntity e : nearby(p, 10.0)) {
            if (e == target) continue;
            fx(e, MobEffects.SLOWNESS, 6, 1);
            fx(e, MobEffects.WEAKNESS, 6, 0);
        }
        fx(p, MobEffects.STRENGTH, 15, 4);
        fx(p, MobEffects.SPEED, 15, 3);
        fx(p, MobEffects.REGENERATION, 15, 2);
        fx(p, MobEffects.RESISTANCE, 15, 1);
    }

    private void registerYandere() {
        add("Yandere", "EPIC: Obsessed and unstoppable when your Darling is near: Speed and Night Vision, plus a deadly devotion. Use /ability to choose your Darling and /ability tether to appear beside them.",
                List.of(MobEffects.SPEED, MobEffects.NIGHT_VISION), 0,
                "Your mind is not your own: you're too obsessed to eat or focus, and you suffer terribly when your Darling is far away.",
                List.of(MobEffects.HUNGER, MobEffects.MINING_FATIGUE), 0);
        body("yandere", "Slim, quick and dangerous.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2),
                mod("step", Attributes.STEP_HEIGHT, ADD, 0.5), mod("scale", Attributes.SCALE, MULT, -0.05));
        passive("yandere", "Devotion: while your Darling is within 20 blocks you get Strength II, Speed II and Regeneration, and they get Resistance. Anyone who hurts your Darling is marked (Weakness, Slowness and Glowing for 10 seconds). If your Darling is 40+ blocks away you suffer withdrawal: Weakness and Slowness.");
        ability("yandere", "Obsession: the nearest player within 40 blocks becomes your Darling. They glow for 10 seconds (you're watching them) and you get Speed III for 10 seconds. Use /ability tether to appear right beside your Darling (60 second cooldown, they are Slowed for 2 seconds in shock).",
                30, (p, server) -> chooseDarling(p, server));
        ultimate("yandere", "Forever Mine: you teleport to your Darling (or the nearest player), who is bound for 8 seconds (Slowness VII, Blindness, Glowing and Wither). You get Strength V, Speed IV, Regeneration III and Resistance II for 15 seconds, and everyone else within 10 blocks is Slowed and Weakened.",
                300, (p, server) -> foreverMine(p, server));
    }

    private int useRed(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
        ServerPlayer p = ctx.getSource().getPlayerOrException();
        if (burnedOut(p)) return 0;
        if (!powerIdOf(p).equals("gojo")) {
            ctx.getSource().sendFailure(Component.literal("Only Gojo can use Red."));
            return 0;
        }
        long now = System.currentTimeMillis();
        long ready = redNextUse.getOrDefault(p.getUUID(), 0L);
        if (now < ready) {
            long left = (ready - now + 999) / 1000;
            ctx.getSource().sendFailure(Component.literal("Red ready in " + left + " seconds."));
            denyFx(p);
            return 0;
        }
        redNextUse.put(p.getUUID(), now + cooldownMillis(p, 25));
        redBlast(p);
        return 1;
    }

    // ---- Hollow Purple (the anime version): Blue and Red merge into a purple sphere that erases everything

    private static final int PURPLE_CHARGE = 50;        // ticks of Blue and Red circling each other
    private static final int PURPLE_FORM = 12;          // ticks the merged sphere hangs before it launches
    private static final double PURPLE_RANGE = 48.0;    // how far the sphere flies
    private static final double PURPLE_RADIUS = 3.5;    // how big the tunnel it erases is

    /** A hollow sphere made of particles. */
    private static void sphere(ServerLevel level, ParticleOptions type, Vec3 c, double radius, int points) {
        double golden = Math.PI * (3.0 - Math.sqrt(5.0));
        for (int i = 0; i < points; i++) {
            double y = 1.0 - 2.0 * (i + 0.5) / points;
            double r = Math.sqrt(Math.max(0.0, 1.0 - y * y));
            double a = golden * i;
            dot(level, type, c.x + Math.cos(a) * r * radius, c.y + y * radius, c.z + Math.sin(a) * r * radius);
        }
    }

    /** Erases blocks in a sphere with no break sounds or particles (so a long tunnel doesn't lag everyone). */
    private int eraseBlocks(ServerLevel level, Vec3 center, double radius) {
        if (!WORLD_EFFECTS) return 0;
        int r = (int) Math.ceil(radius);
        BlockPos c = BlockPos.containing(center);
        int count = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx * dx + dy * dy + dz * dz > radius * radius) continue;
                    BlockPos bp = c.offset(dx, dy, dz);
                    if (!canChange(level, bp, 100.0F)) continue;
                    level.setBlock(bp, Blocks.AIR.defaultBlockState(), 3);
                    if (++count >= 2500) return count;
                }
            }
        }
        return count;
    }

    /** Erases every living thing near the sphere, once each. Returns how many were hit. */
    private int purpleErase(ServerPlayer p, ServerLevel level, Vec3 at, double radius, Set<UUID> hit) {
        int n = 0;
        for (LivingEntity e : livingNear(level, at, radius)) {
            if (e == p || isFriend(p, e) || !hit.add(e.getUUID())) continue;
            e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 1));
            fx(e, MobEffects.WITHER, 6, 1);
            fx(e, MobEffects.SLOWNESS, 8, 4);
            fx(e, MobEffects.WEAKNESS, 8, 2);
            fx(e, MobEffects.BLINDNESS, 8, 0);
            fx(e, MobEffects.NAUSEA, 8, 0);
            fx(e, MobEffects.MINING_FATIGUE, 10, 2);
            n++;
        }
        return n;
    }

    /**
     * Hollow Purple, like the anime: Blue and Red circle each other in front of Gojo, spiral together and merge
     * into a purple sphere. The sphere launches where Gojo is looking and erases everything in its path.
     */
    private void hollowPurple(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        fx(p, MobEffects.SLOWNESS, 4, 4); // Gojo has to hold still while he gathers Blue and Red
        level.getServer().getPlayerList().broadcastSystemMessage(Component.literal(
                "\u00a75\u00a7lSecret Technique: Hollow Purple! \u00a7r\u00a77" + p.getName().getString()
                        + " is combining Blue and Red..."), false);
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.BEACON_ACTIVATE, 2.0F, 0.5F);

        Set<UUID> hit = new HashSet<>();
        Vec3[] dir = {p.getLookAngle().normalize()};
        Vec3[] pos = {null};
        double[] flown = {0.0};
        int[] hits = {0};
        boolean[] done = {false};
        animate(PURPLE_CHARGE + PURPLE_FORM + 40, tick -> {
            if (done[0]) return;
            if (!p.isAlive() || p.isRemoved() || p.level() != level) {
                done[0] = true;
                return;
            }
            Vec3 look = p.getLookAngle().normalize();
            if (tick < PURPLE_CHARGE) {
                // Blue and Red circle each other faster and faster while they close in.
                Vec3 right = look.cross(new Vec3(0.0, 1.0, 0.0));
                right = right.length() < 0.01 ? new Vec3(1.0, 0.0, 0.0) : right.normalize();
                Vec3 up = right.cross(look).normalize();
                Vec3 center = p.getEyePosition().add(look.scale(3.5));
                double t = tick / (double) PURPLE_CHARGE;
                double sep = tick < 20 ? 2.4 : Math.max(0.15, 2.4 * (1.0 - (tick - 20) / 30.0));
                double angle = tick * (0.25 + t * 0.6);
                Vec3 off = right.scale(Math.cos(angle)).add(up.scale(Math.sin(angle))).scale(sep);
                Vec3 blue = center.add(off);
                Vec3 red = center.subtract(off);
                double size = 0.35 + 0.55 * t;
                sphere(level, ParticleTypes.SOUL_FIRE_FLAME, blue, size, 16);
                burst(level, ParticleTypes.ELECTRIC_SPARK, blue.x, blue.y, blue.z, 3, size, 0.05);
                sphere(level, ParticleTypes.FLAME, red, size, 16);
                burst(level, ParticleTypes.CRIMSON_SPORE, red.x, red.y, red.z, 3, size, 0.05);
                if (tick >= 20) line(level, ParticleTypes.WITCH, blue, red, 0.5);
                if (tick % 6 == 0) {
                    sound(level, center.x, center.y, center.z, SoundEvents.ILLUSIONER_CAST_SPELL, 1.0F, 0.5F + (float) t);
                }
                dir[0] = look;
            } else if (tick < PURPLE_CHARGE + PURPLE_FORM) {
                // They collide: a purple sphere swells in front of Gojo.
                int s = tick - PURPLE_CHARGE;
                Vec3 c = p.getEyePosition().add(look.scale(4.0));
                if (s == 0) {
                    burst(level, ParticleTypes.EXPLOSION, c.x, c.y, c.z, 6, 1.0, 0.0);
                    burst(level, ParticleTypes.WITCH, c.x, c.y, c.z, 80, 1.5, 0.4);
                    sound(level, c.x, c.y, c.z, SoundEvents.WARDEN_SONIC_BOOM, 2.0F, 0.8F);
                    sound(level, c.x, c.y, c.z, SoundEvents.LIGHTNING_BOLT_THUNDER, 2.0F, 0.6F);
                    sound(level, c.x, c.y, c.z, SoundEvents.ENDER_DRAGON_GROWL, 1.5F, 0.7F);
                }
                double r = 1.0 + 1.2 * (s / (double) PURPLE_FORM);
                sphere(level, ParticleTypes.WITCH, c, r, 40);
                sphere(level, ParticleTypes.SQUID_INK, c, r * 0.6, 20);
                burst(level, ParticleTypes.PORTAL, c.x, c.y, c.z, 10, r, 0.4);
                dir[0] = look;
                pos[0] = c;
            } else {
                // Launched: it speeds up and erases everything it touches.
                if (pos[0] == null) pos[0] = p.getEyePosition().add(dir[0].scale(4.0));
                int fly = tick - PURPLE_CHARGE - PURPLE_FORM;
                double remaining = Math.min(3.0, 0.8 + fly * 0.25);
                while (remaining > 0.0 && flown[0] < PURPLE_RANGE) {
                    double step = Math.min(1.0, remaining);
                    pos[0] = pos[0].add(dir[0].scale(step));
                    flown[0] += step;
                    remaining -= step;
                    eraseBlocks(level, pos[0], PURPLE_RADIUS);
                    hits[0] += purpleErase(p, level, pos[0], PURPLE_RADIUS + 1.5, hit);
                }
                Vec3 c = pos[0];
                sphere(level, ParticleTypes.WITCH, c, 2.6, 40);
                sphere(level, ParticleTypes.SQUID_INK, c, 1.5, 24);
                burst(level, ParticleTypes.PORTAL, c.x, c.y, c.z, 20, 2.0, 0.6);
                line(level, ParticleTypes.WITCH, c.subtract(dir[0].scale(8.0)), c, 0.5);
                if (fly % 4 == 0) sound(level, c.x, c.y, c.z, SoundEvents.ENDER_DRAGON_GROWL, 1.2F, 0.5F);
                if (flown[0] >= PURPLE_RANGE) {
                    // The end of the line: one last huge blast.
                    done[0] = true;
                    burst(level, ParticleTypes.EXPLOSION, c.x, c.y, c.z, 30, 4.0, 0.0);
                    burst(level, ParticleTypes.WITCH, c.x, c.y, c.z, 150, 5.0, 0.5);
                    sound(level, c.x, c.y, c.z, SoundEvents.WARDEN_SONIC_BOOM, 2.0F, 0.5F);
                    sound(level, c.x, c.y, c.z, SoundEvents.LIGHTNING_BOLT_THUNDER, 2.0F, 0.6F);
                    animate(14, t2 -> ring(level, ParticleTypes.WITCH, c.x, c.y, c.z, 14.0 * (t2 + 1) / 14.0, 60));
                    eraseBlocks(level, c, 7.0);
                    hits[0] += purpleErase(p, level, c, 12.0, hit);
                    fx(p, MobEffects.SLOWNESS, 6, 1);
                    fx(p, MobEffects.WEAKNESS, 6, 1);
                    p.sendSystemMessage(Component.literal(hits[0] == 0
                            ? "\u00a75Hollow Purple hit nothing."
                            : "\u00a75\u00a7lHollow Purple erased " + hits[0] + (hits[0] == 1 ? " target" : " targets") + "."));
                }
            }
        });
    }

    private static void pullToward(ServerLevel level, LivingEntity e, ServerPlayer p) {
        Vec3 d = p.position().subtract(e.position());
        double dist = d.length();
        if (dist < 2.5) return;
        shove(level, e, d.scale(1.0 / dist), dist - 2.0);
    }

    private static void pushAway(ServerLevel level, LivingEntity e, ServerPlayer p, double blocks) {
        Vec3 d = e.position().subtract(p.position());
        d = new Vec3(d.x, 0.0, d.z);
        double dist = d.length();
        Vec3 dir;
        if (dist < 0.01) {
            Vec3 look = p.getLookAngle();
            dir = new Vec3(look.x, 0.0, look.z);
            double len = dir.length();
            dir = len < 0.01 ? new Vec3(1.0, 0.0, 0.0) : dir.scale(1.0 / len);
        } else {
            dir = d.scale(1.0 / dist);
        }
        shove(level, e, dir, blocks);
    }

    /** Moves an entity along a direction until something solid is in the way. */
    private static void shove(ServerLevel level, LivingEntity e, Vec3 dir, double blocks) {
        Vec3 start = e.position();
        double bx = start.x;
        double by = start.y;
        double bz = start.z;
        for (int i = 1; i <= (int) blocks; i++) {
            double x = start.x + dir.x * i;
            double y = start.y + dir.y * i;
            double z = start.z + dir.z * i;
            BlockPos feet = BlockPos.containing(x, y, z);
            BlockPos head = feet.above();
            if (!level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()
                    || !level.getBlockState(head).getCollisionShape(level, head).isEmpty()) {
                break;
            }
            bx = x;
            by = y;
            bz = z;
        }
        if (bx == start.x && by == start.y && bz == start.z) return;
        e.teleportTo(level, bx, by, bz, Set.of(), e.getYRot(), e.getXRot(), true);
    }

    /** Someone killed by Blue wakes up in the Nether. */
    private void sendToNether(ServerPlayer player, MinecraftServer server) {
        ServerLevel nether = server.getLevel(Level.NETHER);
        if (nether == null) {
            player.sendSystemMessage(Component.literal("\u00a7cThe Nether isn't available on this server."));
            return;
        }
        BlockPos spot = findNetherSpot(nether, (int) (player.getX() / 8.0), (int) (player.getZ() / 8.0));
        player.teleportTo(nether, spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5, Set.of(),
                player.getYRot(), player.getXRot(), true);
        fx(player, MobEffects.FIRE_RESISTANCE, 10, 0);
        player.sendSystemMessage(Component.literal("\u00a79\u00a7lBlue dragged you into the Nether..."));
    }

    private BlockPos findNetherSpot(ServerLevel nether, int cx, int cz) {
        for (int attempt = 0; attempt < 12; attempt++) {
            int px = cx + (attempt == 0 ? 0 : random.nextInt(161) - 80);
            int pz = cz + (attempt == 0 ? 0 : random.nextInt(161) - 80);
            nether.getChunk(px >> 4, pz >> 4); // makes sure the chunk exists
            for (int y = 110; y >= 33; y--) {
                BlockPos floor = new BlockPos(px, y, pz);
                BlockPos feet = floor.above();
                BlockPos head = feet.above();
                if (nether.getBlockState(floor).getCollisionShape(nether, floor).isEmpty()) continue;
                if (!nether.getBlockState(floor).getFluidState().isEmpty()) continue;
                if (!nether.getBlockState(feet).getCollisionShape(nether, feet).isEmpty()) continue;
                if (!nether.getBlockState(head).getCollisionShape(nether, head).isEmpty()) continue;
                if (!nether.getBlockState(feet).getFluidState().isEmpty()) continue;
                if (!nether.getBlockState(head).getFluidState().isEmpty()) continue;
                return feet;
            }
        }
        // Nothing safe found: build a small netherrack platform.
        BlockPos base = new BlockPos(cx, 80, cz);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                nether.setBlockAndUpdate(base.offset(dx, 0, dz), Blocks.NETHERRACK.defaultBlockState());
                for (int dy = 1; dy <= 3; dy++) {
                    nether.setBlockAndUpdate(base.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
                }
            }
        }
        return base.above();
    }

    // ------------------------------------------------------- world effects

    /** Set this to false to stop every ability from changing blocks. */
    private static boolean WORLD_EFFECTS = true;
    private static final int MAX_BLOCKS = 3000;

    /** Never touches air, fluids, chests/furnaces/signs (block entities) or unbreakable blocks like bedrock. */
    private static boolean canChange(ServerLevel level, BlockPos pos, float maxHardness) {
        net.minecraft.world.level.block.state.BlockState st = level.getBlockState(pos);
        if (st.isAir() || !st.getFluidState().isEmpty()) return false;
        if (level.getBlockEntity(pos) != null) return false;
        float hardness = st.getDestroySpeed(level, pos);
        return hardness >= 0.0F && hardness <= maxHardness;
    }

    /** Destroys blocks in a sphere. Blocks below minY are left alone (use it to keep the floor). */
    private int blastBlocks(ServerLevel level, Vec3 center, double radius, float maxHardness, boolean drops, int minY) {
        if (!WORLD_EFFECTS) return 0;
        int r = (int) Math.ceil(radius);
        BlockPos c = BlockPos.containing(center);
        int count = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx * dx + dy * dy + dz * dz > radius * radius) continue;
                    BlockPos pos = c.offset(dx, dy, dz);
                    if (pos.getY() < minY || !canChange(level, pos, maxHardness)) continue;
                    level.destroyBlock(pos, drops);
                    if (++count >= MAX_BLOCKS) return count;
                }
            }
        }
        return count;
    }

    /** Tears a tunnel through blocks in a straight line. */
    private int carve(ServerLevel level, Vec3 origin, Vec3 dir, double length, double radius, float maxHardness, boolean drops) {
        int count = 0;
        double step = Math.max(1.0, radius * 0.8);
        for (double d = 1.0; d <= length && count < MAX_BLOCKS; d += step) {
            count += blastBlocks(level, origin.add(dir.scale(d)), radius, maxHardness, drops, Integer.MIN_VALUE);
        }
        return count;
    }

    /** Frost: water turns to ice and the ground gets a layer of snow. */
    private void freezeArea(ServerLevel level, Vec3 center, double radius) {
        if (!WORLD_EFFECTS) return;
        int r = (int) Math.ceil(radius);
        BlockPos c = BlockPos.containing(center);
        int count = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > radius * radius) continue;
                for (int dy = -4; dy <= 4; dy++) {
                    BlockPos pos = c.offset(dx, dy, dz);
                    net.minecraft.world.level.block.state.BlockState st = level.getBlockState(pos);
                    if (st.is(Blocks.WATER) && st.getFluidState().isSource()) {
                        level.setBlockAndUpdate(pos, Blocks.ICE.defaultBlockState());
                    } else if (level.getBlockState(pos.above()).isAir()
                            && st.isFaceSturdy(level, pos, net.minecraft.core.Direction.UP)) {
                        level.setBlockAndUpdate(pos.above(), Blocks.SNOW.defaultBlockState());
                    } else {
                        continue;
                    }
                    if (++count >= MAX_BLOCKS) return;
                }
            }
        }
    }

    /** Fire Walker / Dragon: sets patches of the ground on fire. */
    private void igniteGround(ServerLevel level, Vec3 center, double radius, int chancePercent) {
        if (!WORLD_EFFECTS) return;
        int r = (int) Math.ceil(radius);
        BlockPos c = BlockPos.containing(center);
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > radius * radius) continue;
                for (int dy = -3; dy <= 3; dy++) {
                    BlockPos pos = c.offset(dx, dy, dz);
                    if (!level.getBlockState(pos).isAir()) continue;
                    BlockPos below = pos.below();
                    if (!level.getBlockState(below).isFaceSturdy(level, below, net.minecraft.core.Direction.UP)) continue;
                    if (random.nextInt(100) < chancePercent) level.setBlockAndUpdate(pos, Blocks.FIRE.defaultBlockState());
                }
            }
        }
    }

    /** Plant: dirt turns to grass and flowers pop up. */
    private void growArea(ServerLevel level, Vec3 center, double radius) {
        if (!WORLD_EFFECTS) return;
        net.minecraft.world.level.block.Block[] plants = {
                Blocks.SHORT_GRASS, Blocks.SHORT_GRASS, Blocks.DANDELION, Blocks.POPPY };
        int r = (int) Math.ceil(radius);
        BlockPos c = BlockPos.containing(center);
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > radius * radius) continue;
                for (int dy = -3; dy <= 3; dy++) {
                    BlockPos pos = c.offset(dx, dy, dz);
                    net.minecraft.world.level.block.state.BlockState st = level.getBlockState(pos);
                    if (!level.getBlockState(pos.above()).isAir()) continue;
                    if (st.is(Blocks.DIRT)) {
                        level.setBlockAndUpdate(pos, Blocks.GRASS_BLOCK.defaultBlockState());
                    } else if (st.is(Blocks.GRASS_BLOCK) && random.nextInt(100) < 35) {
                        level.setBlockAndUpdate(pos.above(), plants[random.nextInt(plants.length)].defaultBlockState());
                    }
                }
            }
        }
    }

    /** Sandman: natural dirt and stone on the surface turns to sand. */
    private void desertify(ServerLevel level, Vec3 center, double radius) {
        if (!WORLD_EFFECTS) return;
        int r = (int) Math.ceil(radius);
        BlockPos c = BlockPos.containing(center);
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > radius * radius) continue;
                for (int dy = -4; dy <= 4; dy++) {
                    BlockPos pos = c.offset(dx, dy, dz);
                    net.minecraft.world.level.block.state.BlockState st = level.getBlockState(pos);
                    boolean natural = st.is(Blocks.DIRT) || st.is(Blocks.GRASS_BLOCK) || st.is(Blocks.COARSE_DIRT)
                            || st.is(Blocks.PODZOL) || st.is(Blocks.STONE) || st.is(Blocks.GRANITE)
                            || st.is(Blocks.DIORITE) || st.is(Blocks.ANDESITE);
                    if (!natural) continue;
                    if (!level.getBlockState(pos.above()).isAir() || !canChange(level, pos, 5.0F)) continue;
                    level.setBlockAndUpdate(pos, Blocks.SAND.defaultBlockState());
                }
            }
        }
    }

    /** Stormcaller: a lightning strike on a target (sound, sparks, damage and fire). */
    private void strike(ServerLevel level, LivingEntity target) {
        if (!WORLD_EFFECTS) return;
        Vec3 at = target.position();
        sound(level, at.x, at.y, at.z, SoundEvents.LIGHTNING_BOLT_THUNDER, 1.5F, 1.0F);
        sound(level, at.x, at.y, at.z, SoundEvents.LIGHTNING_BOLT_IMPACT, 1.5F, 1.2F);
        for (int h = 0; h < 24; h++) {
            burst(level, ParticleTypes.ELECTRIC_SPARK, at.x, at.y + h * 0.5, at.z, 4, 0.15, 0.05);
        }
        burst(level, ParticleTypes.END_ROD, at.x, at.y + 1.0, at.z, 12, 0.4, 0.2);
        target.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 1));
        target.igniteForSeconds(4.0F);
        BlockPos feet = BlockPos.containing(at);
        if (level.getBlockState(feet).isAir()
                && level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), net.minecraft.core.Direction.UP)) {
            level.setBlockAndUpdate(feet, Blocks.FIRE.defaultBlockState());
        }
    }

    /** Miner: breaks every ore in range and drops it. */
    private int mineOres(ServerLevel level, Vec3 center, double radius) {
        if (!WORLD_EFFECTS) return 0;
        int r = (int) Math.ceil(radius);
        BlockPos c = BlockPos.containing(center);
        int count = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx * dx + dy * dy + dz * dz > radius * radius) continue;
                    BlockPos pos = c.offset(dx, dy, dz);
                    net.minecraft.world.level.block.state.BlockState st = level.getBlockState(pos);
                    boolean ore = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock())
                            .getPath().endsWith("_ore");
                    if (!ore || !canChange(level, pos, 10.0F)) continue;
                    level.destroyBlock(pos, true);
                    if (++count >= 200) return count;
                }
            }
        }
        return count;
    }

    // ------------------------------------------------------------ epic: Saitama

    private void registerEpicPowers() {
        // Epic roll: 1%, or an operator can /power set <player> saitama
        add("Saitama", "EPIC: The hero who punches for fun. Absurd strength and toughness, every hit shoves enemies back, and one hit in five is a SERIOUS punch.",
                List.of(MobEffects.STRENGTH, MobEffects.SPEED, MobEffects.RESISTANCE, MobEffects.REGENERATION), 1,
                "Hero work on a budget: you're always hungry.", List.of(MobEffects.HUNGER), 1);
        body("saitama", "Bald, ripped and bored: loads of health, brutal hits and a bit of extra reach.",
                mod("health", Attributes.MAX_HEALTH, ADD, 12), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 5),
                mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1.0), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1),
                mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.5), mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 0.5));
        passive("saitama", "Casual Punch: every hit shoves your target 2 blocks back. One hit in five is a Serious Punch: Instant Damage III, Slowness III and a 12 block launch. Every kill heals you 2 hearts.");
        ability("saitama", "Consecutive Normal Punches: a flurry hits everything within 8 blocks (Instant Damage II and Weakness II for 5 seconds) and launches it away, and you get Speed IV and Strength III for 6 seconds.", 25, (p, server) -> {
            ServerLevel level = (ServerLevel) p.level();
            for (LivingEntity e : nearby(p, 8.0)) {
                e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 1));
                fx(e, MobEffects.WEAKNESS, 5, 1);
                pushAway(level, e, p, 7.0);
            }
            ring(level, ParticleTypes.CRIT, p.getX(), p.getY() + 1.0, p.getZ(), 4.0, 40);
            ring(level, ParticleTypes.POOF, p.getX(), p.getY() + 0.5, p.getZ(), 7.0, 50);
            fx(p, MobEffects.SPEED, 6, 3);
            fx(p, MobEffects.STRENGTH, 6, 2);
        });
        ultimate("saitama", "Serious Punch: a shockwave erases everything in a 40 block beam where you look (Instant Damage III, Slowness V, Weakness III and Nausea for 8 seconds) and launches it away. It tears a tunnel through the blocks, and you get Resistance III and Regeneration III for 10 seconds.", 600, (p, server) -> seriousPunch(p));
    }

    private void seriousPunch(ServerPlayer p) {
        ServerLevel level = (ServerLevel) p.level();
        Vec3 origin = p.getEyePosition();
        Vec3 look = p.getLookAngle();
        Vec3 end = origin.add(look.scale(40.0));
        int hit = 0;
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.WARDEN_SONIC_BOOM, 2.0F, 0.7F);
        line(level, ParticleTypes.CLOUD, origin, end, 0.8);
        line(level, ParticleTypes.CRIT, origin, end, 0.5);
        burst(level, ParticleTypes.EXPLOSION, p.getX(), p.getY() + 1.0, p.getZ(), 6, 1.0, 0.0);
        carve(level, origin, look, 40.0, 3.0, 100.0F, false);
        for (LivingEntity e : nearby(p, 40.0)) {
            Vec3 v = e.getEyePosition().subtract(origin);
            double along = v.dot(look);
            if (along < 0.0 || along > 40.0) continue;
            double off = v.subtract(look.scale(along)).length();
            if (off > 4.0) continue;
            e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 2));
            fx(e, MobEffects.SLOWNESS, 8, 4);
            fx(e, MobEffects.WEAKNESS, 8, 2);
            fx(e, MobEffects.NAUSEA, 8, 0);
            shove(level, e, look, 12.0);
            hit++;
        }
        fx(p, MobEffects.RESISTANCE, 10, 2);
        fx(p, MobEffects.REGENERATION, 10, 2);
        p.sendSystemMessage(Component.literal(hit == 0
                ? "\u00a7eSerious Punch hit nothing."
                : "\u00a7e\u00a7lSerious Punch! \u00a7r\u00a77" + hit + (hit == 1 ? " target" : " targets") + " sent flying."));
    }

    // ------------------------------------------------------- rare: Tsundere & Sukuna

    /** Sukuna's slashes: hurts and slows everything around you. */
    private void dismantle(ServerPlayer p, double radius, int amp) {
        ServerLevel level = (ServerLevel) p.level();
        sound(level, p.getX(), p.getY(), p.getZ(), SoundEvents.PLAYER_ATTACK_SWEEP, 1.0F, 0.6F);
        for (LivingEntity e : nearby(p, radius)) {
            if (e.distanceToSqr(p) > radius * radius) continue;
            e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, amp));
            fx(e, MobEffects.SLOWNESS, 4, 1);
            Vec3 m = mid(e);
            burst(level, ParticleTypes.SWEEP_ATTACK, m.x, m.y, m.z, 3, 0.4, 0.0);
            burst(level, ParticleTypes.CRIT, m.x, m.y, m.z, 10, 0.4, 0.2);
        }
    }

    private void registerRarePowers() {
        // Rare rolls: Dragon 3%, Timelord 2%, Tsundere 3%. Epic rolls: Sukuna, Gojo, Yandere and Saitama 1% each (see EPIC_IDS / RARE_IDS).
        // Operators can also /power set <player> tsundere|sukuna|gojo|yandere|saitama.

        // ========================================================= TSUNDERE
        add("Tsundere", "SPECIAL: Hot-headed and fast. You hit hard, anyone who hits you gets told off, and you secretly heal hurt players near you (not that you care).",
                List.of(MobEffects.STRENGTH, MobEffects.SPEED), 0,
                "Too proud to eat properly: you're always a bit hungry.", List.of(MobEffects.HUNGER), 0);
        body("tsundere", "Small, quick and quick-tempered.",
                mod("scale", Attributes.SCALE, MULT, -0.05), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.12),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2), mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1.0));
        passive("tsundere", "Tsun-Tsun: whoever hurts you gets Weakness II and Slowness for 3 seconds. Dere-Dere: players within 8 blocks who are below half health secretly get Regeneration.");
        ability("tsundere", "B-BAKA!: everything within 6 blocks is shoved 5 blocks away and gets Weakness II and Slowness II for 6 seconds, and you get Strength III and Absorption II for 8 seconds.", 30, (p, server) -> {
            ServerLevel level = (ServerLevel) p.level();
            for (LivingEntity e : nearby(p, 6.0)) {
                pushAway(level, e, p, 5.0);
                fx(e, MobEffects.WEAKNESS, 6, 1);
                fx(e, MobEffects.SLOWNESS, 6, 1);
            }
            fx(p, MobEffects.STRENGTH, 8, 2);
            fx(p, MobEffects.ABSORPTION, 8, 1);
            p.sendSystemMessage(Component.literal("\u00a7d\u00a7lB-BAKA! \u00a7r\u00a77Stay away from me!"));
        });
        ultimate("tsundere", "It's Not Like I Like You!: every player within 12 blocks is healed 5 hearts and gets Regeneration III and Resistance II for 10 seconds, while every mob within 12 blocks takes Instant Damage II and gets Weakness III and Slowness III for 8 seconds. You get Strength IV, Speed III, Resistance II and Regeneration II for 15 seconds.", 300, (p, server) -> {
            for (LivingEntity e : everyone(p, 12.0)) {
                if (e instanceof ServerPlayer ally) {
                    ally.heal(10.0F);
                    fx(ally, MobEffects.REGENERATION, 10, 2);
                    fx(ally, MobEffects.RESISTANCE, 10, 1);
                    ally.sendSystemMessage(Component.literal("\u00a7d" + p.getName().getString()
                            + " \u00a77healed you. \u00a7o\"D-don't get the wrong idea!\""));
                } else {
                    e.addEffect(new MobEffectInstance(MobEffects.INSTANT_DAMAGE, 1, 1));
                    fx(e, MobEffects.WEAKNESS, 8, 2);
                    fx(e, MobEffects.SLOWNESS, 8, 2);
                }
            }
            fx(p, MobEffects.STRENGTH, 15, 3);
            fx(p, MobEffects.SPEED, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 1);
            fx(p, MobEffects.REGENERATION, 15, 1);
        });

        // ============================================================ SUKUNA
        add("Sukuna", "EPIC: The King of Curses. Brutally strong, tough and fast, with night-eyed menace. Every hit rends your target, and kills heal you.",
                List.of(MobEffects.STRENGTH, MobEffects.SPEED, MobEffects.RESISTANCE), 1,
                "Mortal chores are beneath you: you're always hungry and you can't be bothered to mine.",
                List.of(MobEffects.HUNGER, MobEffects.MINING_FATIGUE), 0);
        body("sukuna", "Towering and monstrous: huge reach, hard-hitting and sturdy.",
                mod("scale", Attributes.SCALE, MULT, 0.15), mod("health", Attributes.MAX_HEALTH, ADD, 8),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 4), mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1.0),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1.0), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1));
        passive("sukuna", "Cleave: your hits Wither targets for 3 seconds and Slow them. Dismantle: 25% of your hits also slash everything within 4 blocks (Instant Damage and Slowness II). Every kill heals you 3 hearts and gives Strength III for 5 seconds.");
        ability("sukuna", "Dismantle: invisible slashes cut everything within 10 blocks (Instant Damage and Slowness II for 4 seconds), and you get Speed III and Strength III for 6 seconds. The slashes also cut a 10 block trench through soft blocks where you look.", 25, (p, server) -> {
            carve((ServerLevel) p.level(), p.getEyePosition(), p.getLookAngle(), 10.0, 1.5, 8.0F, true);
            dismantle(p, 10.0, 0);
            fx(p, MobEffects.SPEED, 6, 2);
            fx(p, MobEffects.STRENGTH, 6, 2);
        });
        ultimate("sukuna", "Malevolent Shrine: your domain opens for 10 seconds. Everything within 24 blocks of where you cast it is slashed every second, and you get Strength III, Speed III and Resistance II. It shatters soft blocks within 12 blocks (the floor stays). If it meets another domain, they CLASH.", 600, (p, server) -> {
            openDomain(p, server);
        });
    }

    // ------------------------------------------------- screen popup + reroll core

    /** Big title in the middle of the screen showing which power you have. */
    private void showTitle(ServerPlayer player, Power power, boolean returning) {
        boolean epic = isEpic(power.id());
        boolean special = isRare(power.id());
        String color = epic ? "\u00a7d\u00a7l" : special ? "\u00a7b\u00a7l" : "\u00a76\u00a7l";
        String sub;
        if (returning) sub = "\u00a7eYour power";
        else if (epic) sub = "\u00a7a\u00a7lNEW POWER \u00a7d- EPIC!";
        else if (special) sub = "\u00a7a\u00a7lNEW POWER \u00a7b- SPECIAL!";
        else sub = "\u00a7a\u00a7lNEW POWER";
        player.connection.send(new ClientboundSetTitlesAnimationPacket(10, 80, 20));
        player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(sub)));
        player.connection.send(new ClientboundSetTitleTextPacket(Component.literal(color + power.name().toUpperCase())));
        titleFx(player, power, returning);
    }

    /** The Reroll Power core is a heavy core that carries a hidden marker from the crafting recipe. */
    private static boolean isRerollItem(ItemStack stack) {
        if (!stack.is(Items.HEAVY_CORE)) return false;
        net.minecraft.world.item.component.CustomData data =
                stack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
        return data != null && data.copyTag().contains("reroll_power");
    }

    private InteractionResult useRerollItem(net.minecraft.world.entity.player.Player player,
                                            net.minecraft.world.InteractionHand hand) {
        if (!(player instanceof ServerPlayer sp)) return InteractionResult.PASS;
        ItemStack stack = sp.getItemInHand(hand);
        if (!isRerollItem(stack)) return InteractionResult.PASS;
        MinecraftServer server = ((ServerLevel) sp.level()).getServer();
        crackFx(sp);
        Power power = doReroll(sp, server);
        stack.shrink(1);
        server.getPlayerList().broadcastSystemMessage(Component.literal(
                "\u00a7e" + sp.getName().getString() + " \u00a77cracked a \u00a76Reroll Power \u00a77core and became \u00a76"
                        + power.name()), false);
        return InteractionResult.SUCCESS;
    }

    // ------------------------------------------------------- Ultimate Skip item

    /** The Ultimate Skip is a nether star with a hidden marker. Right-click it to reset your ultimate cooldown. */
    private static ItemStack makeSkipItem() {
        ItemStack stack = new ItemStack(Items.NETHER_STAR);
        net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
        tag.putBoolean("skip_ult", true);
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA,
                net.minecraft.world.item.component.CustomData.of(tag));
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                Component.literal("\u00a7c\u00a7lUltimate Skip \u00a77(right-click)"));
        return stack;
    }

    private static boolean isSkipItem(ItemStack stack) {
        if (!stack.is(Items.NETHER_STAR)) return false;
        net.minecraft.world.item.component.CustomData data =
                stack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
        return data != null && data.copyTag().contains("skip_ult");
    }

    private InteractionResult useSpecialItem(net.minecraft.world.entity.player.Player player,
                                             net.minecraft.world.InteractionHand hand) {
        if (player instanceof ServerPlayer sp && heldByTimeStop(sp)) return InteractionResult.FAIL;
        InteractionResult result = useRerollItem(player, hand);
        if (result != InteractionResult.PASS) return result;
        return useSkipItem(player, hand);
    }

    private InteractionResult useSkipItem(net.minecraft.world.entity.player.Player player,
                                          net.minecraft.world.InteractionHand hand) {
        if (!(player instanceof ServerPlayer sp)) return InteractionResult.PASS;
        ItemStack stack = sp.getItemInHand(hand);
        if (!isSkipItem(stack)) return InteractionResult.PASS;
        if (!ultimates.containsKey(powerIdOf(sp))) {
            sp.sendSystemMessage(Component.literal("\u00a77Your power has no ultimate to skip."));
            denyFx(sp);
            return InteractionResult.FAIL;
        }
        long ready = ultNextUse.getOrDefault(sp.getUUID(), 0L);
        if (System.currentTimeMillis() >= ready) {
            sp.sendSystemMessage(Component.literal("\u00a77Your ultimate is already ready, the item was not used."));
            denyFx(sp);
            return InteractionResult.FAIL;
        }
        ultNextUse.remove(sp.getUUID());
        stack.shrink(1);
        readyFx(sp, true);
        crackFx(sp);
        sp.sendSystemMessage(Component.literal("\u00a7c\u00a7lULTIMATE SKIPPED! \u00a7r\u00a77/ultimate is ready right now."));
        return InteractionResult.SUCCESS;
    }

    private int giveSkip(CommandContext<CommandSourceStack> ctx, ServerPlayer target) {
        giveItem(target, makeSkipItem());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "Gave " + target.getName().getString() + " an Ultimate Skip"), true);
        return 1;
    }

    // ------------------------------------------------------------ special moves

    /** Enderman: teleport forward until something solid is in the way (max 14 blocks). */
    private static void blink(ServerPlayer p) {
        blink(p, 14);
    }

    private static void blink(ServerPlayer p, int maxBlocks) {
        ServerLevel level = (ServerLevel) p.level();
        Vec3 start = p.position();
        Vec3 look = p.getLookAngle();
        double bx = start.x;
        double by = start.y;
        double bz = start.z;
        for (int i = 1; i <= maxBlocks; i++) {
            double x = start.x + look.x * i;
            double y = start.y + look.y * i;
            double z = start.z + look.z * i;
            BlockPos feet = BlockPos.containing(x, y, z);
            // Looking slightly down used to hit the floor at once: slide along it instead.
            if (look.y < 0 && !level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()) {
                y = by;
                feet = BlockPos.containing(x, y, z);
            }
            BlockPos head = feet.above();
            if (!level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()
                    || !level.getBlockState(head).getCollisionShape(level, head).isEmpty()) {
                break;
            }
            bx = x;
            by = y;
            bz = z;
        }
        if (bx == start.x && by == start.y && bz == start.z) {
            p.sendSystemMessage(Component.literal("\u00a77Something is blocking your blink."));
            return;
        }
        p.teleportTo(level, bx, by, bz, Set.of(), p.getYRot(), p.getXRot(), true);
    }

    /** Dragon: the player wakes up on an outer End island (or on a small platform if there is only void). */
    private void sendToOuterEnd(ServerPlayer player, MinecraftServer server) {
        ServerLevel end = server.getLevel(Level.END);
        if (end == null) {
            player.sendSystemMessage(Component.literal("\u00a75The End isn't available on this server."));
            return;
        }
        BlockPos spot = findOuterIsland(end);
        player.teleportTo(end, spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5, Set.of(),
                player.getYRot(), player.getXRot(), true);
        player.sendSystemMessage(Component.literal("\u00a75\u00a7lYou awaken on a far-off End island..."));
    }

    private BlockPos findOuterIsland(ServerLevel end) {
        BlockPos last = new BlockPos(1200, 70, 0);
        for (int attempt = 0; attempt < 8; attempt++) {
            double angle = random.nextDouble() * Math.PI * 2;
            int dist = 1100 + random.nextInt(900);
            int cx = (int) (Math.cos(angle) * dist);
            int cz = (int) (Math.sin(angle) * dist);
            last = new BlockPos(cx, 70, cz);
            for (int dx = -48; dx <= 48; dx += 24) {
                for (int dz = -48; dz <= 48; dz += 24) {
                    int px = cx + dx;
                    int pz = cz + dz;
                    end.getChunk(px >> 4, pz >> 4); // makes sure the chunk exists
                    int y = end.getHeight(Heightmap.Types.MOTION_BLOCKING, px, pz);
                    if (y > 30) return new BlockPos(px, y, pz);
                }
            }
        }
        // Only void found: build a small end stone platform.
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                end.setBlockAndUpdate(last.offset(dx, 0, dz), Blocks.END_STONE.defaultBlockState());
            }
        }
        return last.above();
    }

    private void onNewPower(ServerPlayer player, Power power, MinecraftServer server) {
        if (power.id().equals("sukuna")) {
            server.getPlayerList().broadcastSystemMessage(Component.literal(
                    "\u00a74\u00a7lTHE KING OF CURSES HAS RISEN! \u00a7r\u00a7c" + player.getName().getString()
                            + " \u00a74is now Sukuna!"), false);
            return;
        }
        if (power.id().equals("tsundere")) {
            server.getPlayerList().broadcastSystemMessage(Component.literal(
                    "\u00a7d\u00a7lA TSUNDERE APPEARS! \u00a7r\u00a75" + player.getName().getString()
                            + " \u00a7dis now a Tsundere... (not that anyone asked!)"), false);
            return;
        }
        if (power.id().equals("timelord")) {
            history.remove(player.getUUID());
            server.getPlayerList().broadcastSystemMessage(Component.literal(
                    "\u00a7b\u00a7lTIME ITSELF BENDS! \u00a7r\u00a73" + player.getName().getString()
                            + " \u00a7bis now a Time Lord!"), false);
            return;
        }
        if (!power.id().equals("dragon")) return;
        pendingEnd.add(player.getUUID());
        server.getPlayerList().broadcastSystemMessage(Component.literal(
                "\u00a75\u00a7lA DRAGON HAS AWOKEN! \u00a7r\u00a7d" + player.getName().getString()
                        + " \u00a75is now the Dragon!"), false);
    }

    // ------------------------------------------------------------- ultimates

    private void registerUltimates() {
        ultimate("speedster", "Time Stop: time itself stops for 8 seconds. Mobs, arrows, players and the world freeze, and only you can move. You get Speed X, Haste V, Strength III and Resistance II for 12 seconds.", 240, (p, server) -> {
            startTimeStop(p, server);
            fx(p, MobEffects.SPEED, 12, 9);
            fx(p, MobEffects.HASTE, 12, 4);
            fx(p, MobEffects.STRENGTH, 12, 2);
            fx(p, MobEffects.RESISTANCE, 12, 1);
        });

        ultimate("kangaroo", "Sky High: giant jump boost for 10 seconds and slow falling for 40 seconds.", 300, (p, server) -> {
            fx(p, MobEffects.JUMP_BOOST, 10, 12);
            fx(p, MobEffects.SLOW_FALLING, 40, 0);
            fx(p, MobEffects.SPEED, 10, 2);
        });

        ultimate("tank", "Immovable: you take almost no damage for 10 seconds, plus huge absorption.", 300, (p, server) -> {
            fx(p, MobEffects.RESISTANCE, 10, 4);
            fx(p, MobEffects.ABSORPTION, 10, 4);
            fx(p, MobEffects.SLOWNESS, 10, 0);
        });

        ultimate("cat_eyes", "Nine Lives: restore full health, then Resistance III, Speed IV and Jump Boost IV for 15 seconds.", 300, (p, server) -> {
            p.setHealth(p.getMaxHealth());
            fx(p, MobEffects.RESISTANCE, 15, 2);
            fx(p, MobEffects.SPEED, 15, 3);
            fx(p, MobEffects.JUMP_BOOST, 15, 3);
        });

        ultimate("aquaman", "Tsunami: everything within 12 blocks is Slowed and sick for 8 seconds, and you get Dolphin's Grace, Strength III, Regeneration III and Water Breathing for 20 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 12.0)) {
                fx(e, MobEffects.SLOWNESS, 8, 2);
                fx(e, MobEffects.NAUSEA, 8, 0);
            }
            fx(p, MobEffects.DOLPHINS_GRACE, 20, 2);
            fx(p, MobEffects.STRENGTH, 20, 2);
            fx(p, MobEffects.REGENERATION, 20, 2);
            fx(p, MobEffects.WATER_BREATHING, 20, 0);
        });

        ultimate("fire_walker", "Inferno: sets everything within 12 blocks ablaze for 15 seconds, and you get Strength III and Speed II. The ground within 12 blocks catches fire.", 300, (p, server) -> {
            igniteGround((ServerLevel) p.level(), p.position(), 12.0, 20);
            for (LivingEntity e : nearby(p, 12.0)) e.igniteForSeconds(15.0F);
            fx(p, MobEffects.STRENGTH, 15, 2);
            fx(p, MobEffects.SPEED, 15, 1);
        });

        ultimate("hulk", "HULK SMASH: everything within 10 blocks is Slowed and Weakened for 8 seconds, and you get Strength V, Resistance III, Regeneration II and Jump Boost IV for 15 seconds. The smash also shatters blocks within 6 blocks of you (the floor stays).", 300, (p, server) -> {
            blastBlocks((ServerLevel) p.level(), p.position(), 6.0, 6.0F, true, p.blockPosition().getY());
            for (LivingEntity e : nearby(p, 10.0)) {
                fx(e, MobEffects.SLOWNESS, 8, 2);
                fx(e, MobEffects.WEAKNESS, 8, 0);
            }
            fx(p, MobEffects.STRENGTH, 15, 4);
            fx(p, MobEffects.RESISTANCE, 15, 2);
            fx(p, MobEffects.REGENERATION, 15, 1);
            fx(p, MobEffects.JUMP_BOOST, 15, 3);
        });

        ultimate("wolverine", "Berserker Claws: Regeneration VI, Strength IV, Speed III and Resistance II for 15 seconds.", 300, (p, server) -> {
            fx(p, MobEffects.REGENERATION, 15, 5);
            fx(p, MobEffects.STRENGTH, 15, 3);
            fx(p, MobEffects.SPEED, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 1);
        });

        ultimate("ghost", "Spectral Scream: everything within 15 blocks floats up, goes Blind and Nauseous, and you get Speed V for 10 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.LEVITATION, 3, 0);
                fx(e, MobEffects.BLINDNESS, 6, 0);
                fx(e, MobEffects.NAUSEA, 6, 0);
            }
            fx(p, MobEffects.SPEED, 10, 4);
        });

        ultimate("lucky_charm", "Mega Jackpot: five random loot items and Luck V for 60 seconds.", 300, (p, server) -> {
            for (int i = 0; i < 5; i++) giveItem(p, randomLoot());
            fx(p, MobEffects.LUCK, 60, 4);
        });

        ultimate("cheetah", "Hyper Sprint: Speed X for 8 seconds, plus Jump Boost III and slow falling.", 300, (p, server) -> {
            fx(p, MobEffects.SPEED, 8, 9);
            fx(p, MobEffects.JUMP_BOOST, 8, 2);
            fx(p, MobEffects.SLOW_FALLING, 12, 0);
        });

        ultimate("rabbit", "Carrot Rocket: Jump Boost VIII, Speed V and Regeneration II for 10 seconds, and slow falling for 20 seconds.", 300, (p, server) -> {
            fx(p, MobEffects.JUMP_BOOST, 10, 7);
            fx(p, MobEffects.SPEED, 10, 4);
            fx(p, MobEffects.REGENERATION, 10, 1);
            fx(p, MobEffects.SLOW_FALLING, 20, 0);
        });

        ultimate("miner", "Motherlode: Haste X for 20 seconds, Night Vision, and a stash of iron, gold, diamonds and emeralds. Every ore within 10 blocks breaks and drops.", 300, (p, server) -> {
            mineOres((ServerLevel) p.level(), p.position(), 10.0);
            fx(p, MobEffects.HASTE, 20, 9);
            fx(p, MobEffects.NIGHT_VISION, 20, 0);
            giveItem(p, new ItemStack(Items.IRON_INGOT, 16));
            giveItem(p, new ItemStack(Items.GOLD_INGOT, 8));
            giveItem(p, new ItemStack(Items.DIAMOND, 2));
            giveItem(p, new ItemStack(Items.EMERALD, 4));
        });

        ultimate("berserker", "BLOOD RAGE: Strength VI, Speed III and Resistance II for 12 seconds, and you heal 5 hearts.", 300, (p, server) -> {
            p.heal(10.0F);
            fx(p, MobEffects.STRENGTH, 12, 5);
            fx(p, MobEffects.SPEED, 12, 2);
            fx(p, MobEffects.RESISTANCE, 12, 1);
        });

        ultimate("turtle", "Fortress Shell: Resistance V, Absorption V and Regeneration III for 12 seconds, but you are very slow.", 300, (p, server) -> {
            fx(p, MobEffects.RESISTANCE, 12, 4);
            fx(p, MobEffects.ABSORPTION, 12, 4);
            fx(p, MobEffects.REGENERATION, 12, 2);
            fx(p, MobEffects.SLOWNESS, 12, 3);
        });

        ultimate("plant", "Overgrowth: you and every player within 10 blocks get Regeneration IV and Saturation for 15 seconds, and you are fully healed. Dirt within 12 blocks turns to grass and flowers bloom.", 300, (p, server) -> {
            growArea((ServerLevel) p.level(), p.position(), 12.0);
            p.setHealth(p.getMaxHealth());
            for (ServerPlayer other : playersNear(p, server, 10.0)) {
                fx(other, MobEffects.REGENERATION, 15, 3);
                fx(other, MobEffects.SATURATION, 15, 0);
            }
        });

        ultimate("phoenix", "Solar Rebirth: fully heals every player within 15 blocks (you too) and burns every mob within 12 blocks.", 300, (p, server) -> {
            for (ServerPlayer other : playersNear(p, server, 15.0)) {
                other.setHealth(other.getMaxHealth());
                if (other != p) {
                    other.sendSystemMessage(Component.literal(
                            "\u00a76" + p.getName().getString() + " \u00a7efully healed you with Solar Rebirth!"));
                }
            }
            for (LivingEntity e : nearby(p, 12.0)) {
                if (!(e instanceof ServerPlayer)) e.igniteForSeconds(12.0F);
            }
        });

        ultimate("merchant", "Golden Deal: get 12 emeralds, 2 diamonds and 2 golden apples.", 300, (p, server) -> {
            giveItem(p, new ItemStack(Items.EMERALD, 12));
            giveItem(p, new ItemStack(Items.DIAMOND, 2));
            giveItem(p, new ItemStack(Items.GOLDEN_APPLE, 2));
        });

        ultimate("monk", "Enlightenment: full health, then Regeneration III, Resistance III, Strength II and Speed II for 15 seconds.", 300, (p, server) -> {
            p.setHealth(p.getMaxHealth());
            fx(p, MobEffects.REGENERATION, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 2);
            fx(p, MobEffects.STRENGTH, 15, 1);
            fx(p, MobEffects.SPEED, 15, 1);
        });

        ultimate("vampire", "Blood Moon: everything within 12 blocks is Weakened and Slowed, you heal 4 hearts for each one (up to full), and get Strength III and Speed III for 15 seconds.", 300, (p, server) -> {
            int count = 0;
            for (LivingEntity e : nearby(p, 12.0)) {
                fx(e, MobEffects.WEAKNESS, 8, 0);
                fx(e, MobEffects.SLOWNESS, 8, 2);
                count++;
            }
            p.heal(Math.min(40.0F, 8.0F * count));
            fx(p, MobEffects.STRENGTH, 15, 2);
            fx(p, MobEffects.SPEED, 15, 2);
        });

        ultimate("wizard", "Arcane Cataclysm: everything within 15 blocks is lifted, Slowed III and glows for 8 seconds, and you get Absorption IV, Regeneration III and Resistance II for 15 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 15.0)) {
                fx(e, MobEffects.LEVITATION, 2, 0);
                fx(e, MobEffects.SLOWNESS, 8, 2);
                fx(e, MobEffects.GLOWING, 8, 0);
            }
            fx(p, MobEffects.ABSORPTION, 15, 3);
            fx(p, MobEffects.REGENERATION, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 1);
        });

        ultimate("spider", "Spider Swarm: everything within 12 blocks is Slowed VI, Poisoned and Weakened for 8 seconds, and you get Speed III and Jump Boost III.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 12.0)) {
                fx(e, MobEffects.SLOWNESS, 8, 5);
                fx(e, MobEffects.POISON, 8, 1);
                fx(e, MobEffects.WEAKNESS, 8, 0);
            }
            fx(p, MobEffects.SPEED, 12, 2);
            fx(p, MobEffects.JUMP_BOOST, 12, 2);
        });

        ultimate("ninja", "Vanish: everything within 10 blocks goes Blind for 6 seconds, and you turn invisible with Speed VI and Jump Boost III for 15 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 10.0)) fx(e, MobEffects.BLINDNESS, 6, 0);
            fx(p, MobEffects.INVISIBILITY, 15, 0);
            fx(p, MobEffects.SPEED, 15, 5);
            fx(p, MobEffects.JUMP_BOOST, 15, 2);
        });

        ultimate("angel", "Divine Intervention: every player within 20 blocks is fully healed and gets Absorption IV, Regeneration III and Resistance II for 20 seconds.", 300, (p, server) -> {
            for (ServerPlayer other : playersNear(p, server, 20.0)) {
                other.setHealth(other.getMaxHealth());
                fx(other, MobEffects.ABSORPTION, 20, 3);
                fx(other, MobEffects.REGENERATION, 20, 2);
                fx(other, MobEffects.RESISTANCE, 20, 1);
                if (other != p) {
                    other.sendSystemMessage(Component.literal(
                            "\u00a7f" + p.getName().getString() + " \u00a7echanneled Divine Intervention for you!"));
                }
            }
        });

        ultimate("enderman", "Void Walk: teleport up to 40 blocks forward, then get Speed III, Resistance II and Jump Boost for 10 seconds.", 300, (p, server) -> {
            blink(p, 40);
            fx(p, MobEffects.SPEED, 10, 2);
            fx(p, MobEffects.RESISTANCE, 10, 1);
            fx(p, MobEffects.JUMP_BOOST, 10, 1);
        });

        ultimate("zombie", "Zombie Apocalypse: everything within 12 blocks gets Hunger V, Nausea, Weakness and Slowness II for 10 seconds, and you get Strength III, Resistance III and Regeneration II for 15 seconds.", 300, (p, server) -> {
            for (LivingEntity e : nearby(p, 12.0)) {
                fx(e, MobEffects.HUNGER, 10, 4);
                fx(e, MobEffects.NAUSEA, 10, 0);
                fx(e, MobEffects.WEAKNESS, 10, 0);
                fx(e, MobEffects.SLOWNESS, 10, 1);
            }
            fx(p, MobEffects.STRENGTH, 15, 2);
            fx(p, MobEffects.RESISTANCE, 15, 2);
            fx(p, MobEffects.REGENERATION, 15, 1);
        });

        ultimate("jester", "Chaos Magic: six random good effects for you for 30 seconds, and everything within 10 blocks gets two random bad ones.", 300, (p, server) -> {
            List<Holder<MobEffect>> good = new ArrayList<>(goodEffects);
            Collections.shuffle(good, random);
            for (int i = 0; i < 6; i++) fx(p, good.get(i), 30, 2);
            List<Holder<MobEffect>> bad = new ArrayList<>(List.of(
                    MobEffects.SLOWNESS, MobEffects.WEAKNESS, MobEffects.HUNGER, MobEffects.NAUSEA,
                    MobEffects.BLINDNESS, MobEffects.GLOWING, MobEffects.MINING_FATIGUE));
            for (LivingEntity e : nearby(p, 10.0)) {
                Collections.shuffle(bad, random);
                fx(e, bad.get(0), 8, 0);
                fx(e, bad.get(1), 8, 0);
            }
        });

        ultimate("dragon", "Dragon's Wrath: a huge burst of fire around you, plus Strength, Resistance, Regeneration and Speed. Grows from 8 blocks and 10 seconds as a baby to 18 blocks and 20 seconds as an adult.", 600, (p, server) -> {
            int stage = dragonStage(p);
            double radius = new double[] {8.0, 12.0, 18.0}[stage];
            int seconds = new int[] {10, 15, 20}[stage];
            igniteGround((ServerLevel) p.level(), p.position(), radius, 20);
            for (LivingEntity e : nearby(p, radius)) {
                e.igniteForSeconds(seconds);
                fx(e, MobEffects.WEAKNESS, 10, stage == 2 ? 1 : 0);
                fx(e, MobEffects.SLOWNESS, 10, 1);
            }
            fx(p, MobEffects.STRENGTH, seconds, new int[] {1, 2, 4}[stage]);
            fx(p, MobEffects.RESISTANCE, seconds, stage);
            fx(p, MobEffects.REGENERATION, seconds, stage);
            fx(p, MobEffects.SPEED, seconds, stage);
        });
    }

    // ---------------------------------------------------------- passive texts

    private void passive(String powerId, String text) {
        passives.put(powerId, text);
    }

    private void registerPassiveTexts() {
        passive("speedster", "Slipstream: sprinting gives you Speed VII, Haste IV, Jump Boost II and Resistance, and lets you run across water (sprint onto it, then walk or stand on it; sneak to drop in). Sprint into a wall to run up it. Sprint with Speed X (use /ability) for 5 seconds to run up to 3 minutes back in time (once every 3 minutes). Sprinting hits also hurt extra and slow the target.");
        passive("kangaroo", "Power Legs: while sprinting your jumps are even higher (Jump Boost VI).");
        passive("tank", "Armor Up: below half health you get Resistance II.");
        passive("cat_eyes", "Claws: your hits slow your prey for 3 seconds.");
        passive("aquaman", "Water Born: in water you get Strength II and Regeneration II.");
        passive("fire_walker", "Everything you hit catches fire.");
        passive("hulk", "Rage: whenever you take damage you get Strength III for 6 seconds.");
        passive("wolverine", "Healing Factor: every kill heals you 3 hearts.");
        passive("ghost", "Spectral: you can fly (the only power that can).");
        passive("lucky_charm", "Lucky Streak: 15% of your kills give you bonus loot.");
        passive("cheetah", "Top Speed: sprinting gives you Speed VI.");
        passive("rabbit", "Skittish: when you take damage you get Speed III for 5 seconds.");
        passive("miner", "Deep Delver: below Y=50 you dig at Haste V.");
        passive("berserker", "Last Stand: at 3 hearts or less you get Strength III and Speed II. Kills pump you up too.");
        passive("turtle", "Shell: when you take damage you get Resistance II for 3 seconds.");
        passive("plant", "Photosynthesis: you regenerate while it rains.");
        passive("phoenix", "Rise from the Ashes: a deadly hit revives you in flames (once every 5 minutes).");
        passive("merchant", "Bounty: 25% of your kills drop an emerald into your inventory.");
        passive("monk", "Meditate: sneaking gives you Regeneration II and Resistance.");
        passive("vampire", "Blood Feast: every kill heals you 4 hearts.");
        passive("wizard", "Hex: your hits mark targets with a glowing outline for 6 seconds.");
        passive("spider", "Venom: your hits poison targets for 4 seconds.");
        passive("ninja", "Shadow Step: hitting something gives you Speed II for 3 seconds.");
        passive("angel", "Halo: players within 6 blocks slowly regenerate.");
        passive("enderman", "Evasive: 20% chance to blink away when you take damage.");
        passive("zombie", "Infection: your hits give targets Hunger II for 6 seconds.");
        passive("jester", "Chaos: every so often you randomly get a good effect for 8 seconds.");
        passive("dragon", "Dragon Fire: everything you hit burns, and in the End you get Regeneration II and Speed II.");
    }

    // ---------------------------------------------------------------- bodies

    private static Mod mod(String key, Holder<Attribute> attribute, AttributeModifier.Operation op, double amount) {
        return new Mod(Identifier.fromNamespaceAndPath("random_powers", "power_" + key), attribute, amount, op);
    }

    private void body(String powerId, String text, Mod... mods) {
        bodies.put(powerId, new Body(text, List.of(mods)));
    }

    private void registerBodies() {
        body("speedster", "Slim, light and built for speed: fast even when walking, tougher than you look and no fall damage.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.45), mod("scale", Attributes.SCALE, MULT, -0.1),
                mod("health", Attributes.MAX_HEALTH, ADD, 6), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 30));
        body("kangaroo", "Strong legs: super jumps, no fall damage from short drops and a mean kick.",
                mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.5), mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 5),
                mod("health", Attributes.MAX_HEALTH, ADD, 4), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1));
        body("tank", "Huge, heavy and hard to push around.",
                mod("scale", Attributes.SCALE, MULT, 0.3), mod("health", Attributes.MAX_HEALTH, ADD, 10),
                mod("armor", Attributes.ARMOR, ADD, 4), mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.5));
        body("cat_eyes", "Small and quick like a cat, always landing on your feet, with sharper claws and tougher bones.",
                mod("scale", Attributes.SCALE, MULT, -0.25), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1),
                mod("step", Attributes.STEP_HEIGHT, ADD, 0.4), mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 20),
                mod("health", Attributes.MAX_HEALTH, ADD, 4), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1.5));
        body("aquaman", "Built for the water, and strong enough to fight on land too.",
                mod("water", Attributes.WATER_MOVEMENT_EFFICIENCY, ADD, 0.6), mod("oxygen", Attributes.OXYGEN_BONUS, ADD, 5),
                mod("health", Attributes.MAX_HEALTH, ADD, 4), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1.5));
        body("fire_walker", "Burning hot fists.",
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 3),
                mod("health", Attributes.MAX_HEALTH, ADD, 4));
        body("hulk", "Giant, strong and long-armed.",
                mod("scale", Attributes.SCALE, MULT, 0.5), mod("health", Attributes.MAX_HEALTH, ADD, 6),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 3), mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.3),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1));
        body("wolverine", "Claws: you hit faster and harder.",
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 2), mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1.5));
        body("ghost", "Light as air, a bit quicker and a little sturdier.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.15),
                mod("health", Attributes.MAX_HEALTH, ADD, 4));
        body("lucky_charm", "Pure luck, and it even makes you a little tougher.",
                mod("luck", Attributes.LUCK, ADD, 3),
                mod("health", Attributes.MAX_HEALTH, ADD, 6), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1));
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
                mod("scale", Attributes.SCALE, MULT, 0.2), mod("health", Attributes.MAX_HEALTH, ADD, 8),
                mod("armor", Attributes.ARMOR, ADD, 2));
        body("phoenix", "Light wings: floaty jumps and soft landings.",
                mod("gravity", Attributes.GRAVITY, MULT, -0.25), mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.3),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 10));
        body("merchant", "Long reach for grabbing deals, and a well-padded coat for bad ones.",
                mod("block_reach", Attributes.BLOCK_INTERACTION_RANGE, ADD, 2),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1),
                mod("health", Attributes.MAX_HEALTH, ADD, 6), mod("armor", Attributes.ARMOR, ADD, 3));
        body("monk", "Fit and focused.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1),
                mod("health", Attributes.MAX_HEALTH, ADD, 2));
        body("vampire", "Pale, lean and sharp.",
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1),
                mod("health", Attributes.MAX_HEALTH, ADD, 4));
        body("wizard", "Tall, frail and long-reaching with your staff.",
                mod("scale", Attributes.SCALE, MULT, 0.1), mod("health", Attributes.MAX_HEALTH, ADD, 2),
                mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1.5),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1));
        body("spider", "Tiny with strong legs.",
                mod("scale", Attributes.SCALE, MULT, -0.3), mod("step", Attributes.STEP_HEIGHT, ADD, 1.0),
                mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.3), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1));
        body("ninja", "Light, fast and you land softly.",
                mod("scale", Attributes.SCALE, MULT, -0.1), mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.2),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 8), mod("attack_speed", Attributes.ATTACK_SPEED, ADD, 1));
        body("angel", "Sturdy halo and feather-light landings.",
                mod("health", Attributes.MAX_HEALTH, ADD, 8), mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 10),
                mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.2),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1.5), mod("armor", Attributes.ARMOR, ADD, 2));
        body("enderman", "Tall, long-armed and you land safely.",
                mod("scale", Attributes.SCALE, MULT, 0.2), mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 15),
                mod("health", Attributes.MAX_HEALTH, ADD, 4), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1.5));
        body("zombie", "Tough rotten flesh.",
                mod("health", Attributes.MAX_HEALTH, ADD, 6), mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.3));
        body("jester", "Small, bouncy and quick, and surprisingly hard to put down.",
                mod("scale", Attributes.SCALE, MULT, -0.1), mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.2),
                mod("speed", Attributes.MOVEMENT_SPEED, MULT, 0.1),
                mod("health", Attributes.MAX_HEALTH, ADD, 4), mod("attack", Attributes.ATTACK_DAMAGE, ADD, 1));
        body("dragon", "Enormous, armored and mighty.",
                mod("scale", Attributes.SCALE, MULT, 0.6), mod("health", Attributes.MAX_HEALTH, ADD, 20),
                mod("attack", Attributes.ATTACK_DAMAGE, ADD, 4), mod("armor", Attributes.ARMOR, ADD, 6),
                mod("kb", Attributes.KNOCKBACK_RESISTANCE, ADD, 0.5), mod("step", Attributes.STEP_HEIGHT, ADD, 1.0),
                mod("jump", Attributes.JUMP_STRENGTH, MULT, 0.4), mod("reach", Attributes.ENTITY_INTERACTION_RANGE, ADD, 1.5),
                mod("fall", Attributes.SAFE_FALL_DISTANCE, ADD, 20));
    }

    // ---------------------------------------------------------------- powers

    private void add(String name, String upside, List<Holder<MobEffect>> buffs, int buffAmp,
                     String downside, List<Holder<MobEffect>> debuffs, int debuffAmp) {
        String id = name.toLowerCase().replace(' ', '_');
        // Shown as "Time Lord"; the id stays "timelord" so saved data still works.
        String shown = id.equals("timelord") ? "Time Lord" : name;
        powers.put(id, new Power(id, shown, upside, buffs, buffAmp, downside, debuffs, debuffAmp));
    }

    private void registerPowers() {
        add("Speedster", "RARE: The fastest thing alive. You stop time, run back into the past, run across water, hit like a truck at full sprint and fall from any height.",
                List.of(MobEffects.SPEED), 3,
                "No drawback.", List.of(), 0);

        add("Kangaroo", "Huge jumps and soft landings.", List.of(MobEffects.JUMP_BOOST, MobEffects.SLOW_FALLING), 3,
                "All that bouncing makes you starving.", List.of(MobEffects.HUNGER), 0);

        add("Tank", "Extra hearts and damage resistance.", List.of(MobEffects.HEALTH_BOOST, MobEffects.RESISTANCE), 2,
                "You move like a boulder.", List.of(MobEffects.SLOWNESS), 0);

        add("Cat Eyes", "You see perfectly in the dark, run fast and jump high.",
                List.of(MobEffects.NIGHT_VISION, MobEffects.SPEED, MobEffects.JUMP_BOOST), 1,
                "No drawback.", List.of(), 0);

        add("Aquaman", "Breathe underwater and swim like a dolphin. In water you get stronger and heal.", List.of(MobEffects.WATER_BREATHING, MobEffects.DOLPHINS_GRACE), 0,
                "Dry land makes you weak.", List.of(MobEffects.WEAKNESS), 0);

        add("Fire Walker", "Fire and lava can't hurt you, and everything you hit catches fire.", List.of(MobEffects.FIRE_RESISTANCE), 0,
                "Being this hot burns calories.", List.of(MobEffects.HUNGER), 0);

        add("Hulk", "Hit hard and mine fast.", List.of(MobEffects.STRENGTH, MobEffects.HASTE), 1,
                "HULK HUNGRY. HULK ALWAYS HUNGRY.", List.of(MobEffects.HUNGER), 2);

        add("Wolverine", "You heal constantly, and every kill heals you more.", List.of(MobEffects.REGENERATION), 1,
                "Healing takes all your strength.", List.of(MobEffects.WEAKNESS), 0);

        add("Ghost", "Nobody can see you, and you can FLY.", List.of(MobEffects.INVISIBILITY), 0,
                "Too spooky for armor: Ghosts can't wear any.", List.of(), 0);

        add("Lucky Charm", "Great loot luck, and you move and mine faster.",
                List.of(MobEffects.LUCK, MobEffects.SPEED, MobEffects.HASTE), 1,
                "No drawback.", List.of(), 0);

        // ---- new powers ----
        add("Cheetah", "Absurdly fast.", List.of(MobEffects.SPEED), 3,
                "Sprinting burns through your food.", List.of(MobEffects.HUNGER), 1);

        add("Rabbit", "Quick and bouncy.", List.of(MobEffects.SPEED, MobEffects.JUMP_BOOST), 1,
                "Tiny paws, tiny punches.", List.of(MobEffects.WEAKNESS), 0);

        add("Miner", "Dig like crazy and see in the dark. Underground you dig at Haste V.", List.of(MobEffects.HASTE, MobEffects.NIGHT_VISION), 2,
                "Short legs from all those caves.", List.of(MobEffects.SLOWNESS), 0);

        add("Berserker", "Hit like a truck. Every kill pumps you up, and at low health you go into a Last Stand rage.", List.of(MobEffects.STRENGTH), 2,
                "Rage blurs your vision.", List.of(MobEffects.NAUSEA), 0);

        add("Turtle", "Very tough, hits hard and you can breathe underwater.",
                List.of(MobEffects.RESISTANCE, MobEffects.WATER_BREATHING), 2,
                "A bit slow.", List.of(MobEffects.SLOWNESS), 0);

        add("Plant", "Never hungry, slowly heal, and rain makes you regenerate.", List.of(MobEffects.SATURATION, MobEffects.REGENERATION), 0,
                "Frail and floppy.", List.of(MobEffects.WEAKNESS), 0);

        add("Phoenix", "Fireproof, you heal, and you rise from the ashes: a deadly hit revives you in flames (once every 5 minutes).", List.of(MobEffects.FIRE_RESISTANCE, MobEffects.REGENERATION), 0,
                "Wings are bad at digging.", List.of(MobEffects.MINING_FATIGUE), 0);

        add("Merchant", "Villagers give you huge discounts, and you're quick and tough.",
                List.of(MobEffects.HERO_OF_THE_VILLAGE), 4,
                "No drawback.", List.of(), 0);

        add("Monk", "Balanced: a bit stronger, faster and healthier. Sneak to meditate and heal.", List.of(MobEffects.STRENGTH, MobEffects.SPEED, MobEffects.REGENERATION), 0,
                "Fasting makes you hungry.", List.of(MobEffects.HUNGER), 0);


        // ---- more powers ----
        add("Vampire", "Strong, fast and sharp-eyed, and every kill heals you.",
                List.of(MobEffects.STRENGTH, MobEffects.NIGHT_VISION, MobEffects.SPEED), 0,
                "You thirst for blood: you're constantly hungry.", List.of(MobEffects.HUNGER), 2);

        add("Wizard", "Lucky, sharp-eyed and protected by magic.",
                List.of(MobEffects.LUCK, MobEffects.NIGHT_VISION, MobEffects.RESISTANCE), 1,
                "No drawback.", List.of(), 0);

        add("Spider", "Quick and sneaky, and you hop up ledges.",
                List.of(MobEffects.SPEED, MobEffects.JUMP_BOOST, MobEffects.NIGHT_VISION), 0,
                "Brittle little legs: your punches are weak.", List.of(MobEffects.WEAKNESS), 0);

        add("Ninja", "Silent and fast: great speed and jumps.", List.of(MobEffects.SPEED, MobEffects.JUMP_BOOST), 1,
                "Always on the move: you burn food fast.", List.of(MobEffects.HUNGER), 1);

        add("Angel", "Float down softly, regenerate, and move quickly under heaven's protection.",
                List.of(MobEffects.SLOW_FALLING, MobEffects.REGENERATION, MobEffects.RESISTANCE, MobEffects.SPEED), 0,
                "No drawback.", List.of(), 0);

        add("Enderman", "Fast, tall and you can blink forward.", List.of(MobEffects.SPEED, MobEffects.JUMP_BOOST), 0,
                "Long skinny arms: your punches are weak.", List.of(MobEffects.WEAKNESS), 0);

        add("Zombie", "Rotten but tough: resistance and strength.", List.of(MobEffects.RESISTANCE, MobEffects.STRENGTH), 0,
                "Shambling and always hungry.", List.of(MobEffects.SLOWNESS, MobEffects.HUNGER), 0);

        add("Jester", "Fortune favors fools: you're very lucky, quick and bouncy.",
                List.of(MobEffects.LUCK, MobEffects.SPEED, MobEffects.JUMP_BOOST), 1,
                "No drawback.", List.of(), 0);

        // ---- SPECIAL (rare 3% roll, or an operator can /power set <player> dragon) ----
        add("Dragon", "SPECIAL: you start as a baby and grow every 30 minutes you play. Babies fly for 10 seconds, teens for 2 minutes, adults freely. Fireproof and strong. You start on a far-off End island, your hits set things on fire, and in the End you are unstoppable.",
                List.of(MobEffects.FIRE_RESISTANCE), 1,
                "Babies and teens are always hungry and clumsy with tools.", List.of(), 0);
    }
}
