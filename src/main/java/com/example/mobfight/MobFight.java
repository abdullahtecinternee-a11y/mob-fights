package com.example.mobfight;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.IronGolem;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Slime;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

public class MobFight implements ModInitializer {
    private static final List<Fight> FIGHTS = new ArrayList<>();
    private static int ticks = 0;
    private static boolean scoreboard = false;

    // ffa: every mob type is its own side. Otherwise there are two sides, listed in "types".
    private static final class Fight {
        ServerLevel level;
        BlockPos center;
        boolean ffa;
        List<List<EntityType<?>>> types = new ArrayList<>();
        List<List<Mob>> sides = new ArrayList<>();
        Map<Integer, Set<String>> boosts = new HashMap<>(); // champion mode
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> dispatcher.register(
            literal("mobfight")
                .requires(source -> source.hasPermission(2))
                .then(literal("stop").executes(ctx -> end(ctx.getSource(), false)))
                .then(literal("clear").executes(ctx -> end(ctx.getSource(), true)))
                .then(literal("spawn")
                    .then(mobArg(access, "mob1").then(mobArg(access, "mob2")
                        .then(argument("count", IntegerArgumentType.integer(1, 50))
                            .executes(ctx -> startDuel(ctx, IntegerArgumentType.getInteger(ctx, "count")))))))
                .then(literal("team")
                    .then(mobArg(access, "mob1").then(mobArg(access, "mob2")
                        .then(mobArg(access, "mob3").then(mobArg(access, "mob4")
                            .executes(ctx -> start(ctx.getSource(), false, List.of(
                                List.of(type(ctx, "mob1"), type(ctx, "mob2")),
                                List.of(type(ctx, "mob3"), type(ctx, "mob4"))))))))))
                .then(literal("ffa").executes(ctx -> start(ctx.getSource(), true, List.of())))
                .then(literal("scoreboard")
                    .then(literal("on").executes(ctx -> setScoreboard(ctx.getSource(), true)))
                    .then(literal("off").executes(ctx -> setScoreboard(ctx.getSource(), false))))
                .then(literal("champion")
                    .then(champion("team1", 0))
                    .then(champion("team2", 1)))
                .then(mobArg(access, "mob1").then(mobArg(access, "mob2")
                    .executes(ctx -> startDuel(ctx, 0))))
        ));

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % 10 != 0) return; // twice a second
            FIGHTS.removeIf(fight -> {
                scan(fight, server.getPlayerList().getViewDistance() * 16); // new mobs join in
                List<List<Mob>> alive = fight.sides.stream().filter(side -> !side.isEmpty()).toList();
                if (alive.size() < 2) {
                    Component message = alive.isEmpty()
                        ? Component.literal("Mob fight: draw!")
                        : Component.literal("Mob fight winner: ").append(names(fight, alive.get(0)));
                    server.getPlayerList().broadcastSystemMessage(message, false);
                    reset(fight);
                    return true;
                }
                for (List<Mob> side : alive) {
                    List<Mob> enemies = alive.stream().filter(other -> other != side).flatMap(List::stream).toList();
                    side.forEach(mob -> attack(mob, enemies));
                }
                if (scoreboard) {
                    MutableComponent line = Component.empty();
                    for (int i = 0; i < alive.size() && i < 5; i++) { // top of the list only, to fit the screen
                        if (i > 0) line.append(" | ");
                        line.append(names(fight, alive.get(i))).append(": " + alive.get(i).size());
                    }
                    if (alive.size() > 5) line.append(" | +" + (alive.size() - 5) + " more");
                    server.getPlayerList().broadcastSystemMessage(line, true); // above the hotbar
                }
                return false;
            });
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> FIGHTS.clear());
    }

    private static void attack(Mob mob, List<Mob> enemies) {
        Mob target = null;
        for (Mob enemy : enemies) {
            if (enemy.level() == mob.level() && (target == null || mob.distanceToSqr(enemy) < mob.distanceToSqr(target))) {
                target = enemy;
            }
        }
        if (target == null) return;

        mob.setTarget(target);
        mob.getBrain().setMemory(MemoryModuleType.ATTACK_TARGET, target); // piglins, hoglins etc.
        if (mob instanceof Warden warden) warden.increaseAngerAt(target, 150, false);

        // Cows, pigs, sheep, slimes and so on can't attack mobs on their own, so we do it for them
        boolean attacksByItself = !(mob instanceof Slime)
            && (mob instanceof Enemy || mob instanceof IronGolem || mob instanceof Wolf);
        if (!attacksByItself) {
            mob.getNavigation().moveTo(target, 1.3);
            double reach = mob.getBbWidth() + target.getBbWidth() / 2 + 1.0;
            if (mob.distanceToSqr(target) <= reach * reach) {
                AttributeInstance damage = mob.getAttribute(Attributes.ATTACK_DAMAGE);
                float amount = damage == null ? 3.0F : Math.max(3.0F, (float) damage.getValue());
                target.hurtServer((ServerLevel) mob.level(), mob.damageSources().mobAttack(mob), amount);
            }
        }
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Holder.Reference<EntityType<?>>> mobArg(
            CommandBuildContext access, String name) {
        return argument(name, ResourceArgument.resource(access, Registries.ENTITY_TYPE));
    }

    private static EntityType<?> type(CommandContext<CommandSourceStack> ctx, String name) throws CommandSyntaxException {
        return ResourceArgument.getSummonableEntityType(ctx, name).value();
    }

    private static int startDuel(CommandContext<CommandSourceStack> ctx, int spawnCount) throws CommandSyntaxException {
        EntityType<?> type1 = type(ctx, "mob1");
        EntityType<?> type2 = type(ctx, "mob2");
        CommandSourceStack source = ctx.getSource();
        if (spawnCount > 0 && type1 != type2) {
            BlockPos center = BlockPos.containing(source.getPosition());
            spawn(source.getLevel(), type1, center.offset(-5, 0, 0), spawnCount);
            spawn(source.getLevel(), type2, center.offset(5, 0, 0), spawnCount);
        }
        return start(source, false, List.of(List.of(type1), List.of(type2)));
    }

    private static int start(CommandSourceStack source, boolean ffa, List<List<EntityType<?>>> types) {
        if (!ffa && types.get(0).stream().anyMatch(types.get(1)::contains)) {
            source.sendFailure(Component.literal("A mob can't be on both teams."));
            return 0;
        }
        Fight fight = new Fight();
        fight.level = source.getLevel();
        fight.center = BlockPos.containing(source.getPosition());
        fight.ffa = ffa;
        fight.types.addAll(types);
        scan(fight, source.getServer().getPlayerList().getViewDistance() * 16);
        if (fight.sides.stream().filter(side -> !side.isEmpty()).count() < 2) {
            source.sendFailure(Component.literal("Not enough mobs nearby for two sides."));
            return 0;
        }
        FIGHTS.forEach(MobFight::reset);
        FIGHTS.clear(); // one fight at a time
        FIGHTS.add(fight);
        source.sendSuccess(() -> Component.literal("Fight started!"), true);
        return 1;
    }

    // Collects every loaded mob in the fight within render distance of where the command was used
    private static void scan(Fight fight, int radius) {
        AABB area = new AABB(fight.center).inflate(radius, 384, radius);
        fight.sides.clear();
        if (fight.ffa) {
            Map<EntityType<?>, List<Mob>> byType = new LinkedHashMap<>();
            for (Mob mob : fight.level.getEntitiesOfClass(Mob.class, area, Mob::isAlive)) {
                byType.computeIfAbsent(mob.getType(), key -> new ArrayList<>()).add(mob);
            }
            byType.values().forEach(found -> fill(fight.sides, found));
        } else {
            for (List<EntityType<?>> side : fight.types) {
                fill(fight.sides, fight.level.getEntitiesOfClass(Mob.class, area,
                    m -> side.contains(m.getType()) && m.isAlive()));
            }
            fight.boosts.forEach((index, stats) ->
                fight.sides.get(index).forEach(mob -> stats.forEach(stat -> boost(mob, stat))));
        }
    }

    private static Component names(Fight fight, List<Mob> side) {
        if (fight.ffa) return side.get(0).getType().getDescription();
        MutableComponent name = Component.empty();
        List<EntityType<?>> types = fight.types.get(fight.sides.indexOf(side));
        for (int i = 0; i < types.size(); i++) {
            if (i > 0) name.append(" + ");
            name.append(types.get(i).getDescription());
        }
        return name;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> champion(String name, int index) {
        LiteralArgumentBuilder<CommandSourceStack> node = literal(name);
        for (String stat : List.of("health", "armor", "speed")) {
            node.then(literal(stat).executes(ctx -> {
                if (FIGHTS.isEmpty() || FIGHTS.get(0).ffa) {
                    ctx.getSource().sendFailure(Component.literal("Start a duel or team fight first."));
                    return 0;
                }
                FIGHTS.get(0).boosts.computeIfAbsent(index, key -> new HashSet<>()).add(stat);
                ctx.getSource().sendSuccess(() -> Component.literal(name + " got a " + stat + " boost!"), true);
                return 1;
            }));
        }
        return node;
    }

    private static Holder<Attribute> attribute(String stat) {
        return switch (stat) {
            case "health" -> Attributes.MAX_HEALTH;
            case "armor" -> Attributes.ARMOR;
            default -> Attributes.MOVEMENT_SPEED;
        };
    }

    private static ResourceLocation boostId(String stat) {
        return ResourceLocation.fromNamespaceAndPath("mobfight", stat);
    }

    // health: double, armor: +10, speed: +50%
    private static void boost(Mob mob, String stat) {
        AttributeInstance instance = mob.getAttribute(attribute(stat));
        if (instance == null || instance.hasModifier(boostId(stat))) return;
        instance.addTransientModifier(new AttributeModifier(boostId(stat),
            stat.equals("armor") ? 10.0 : stat.equals("health") ? 1.0 : 0.5,
            stat.equals("armor") ? AttributeModifier.Operation.ADD_VALUE : AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
        if (stat.equals("health")) mob.setHealth(mob.getMaxHealth());
    }

    // Removes champion boosts and calms the mobs down
    private static void reset(Fight fight) {
        for (List<Mob> side : fight.sides) {
            for (Mob mob : side) {
                for (String stat : List.of("health", "armor", "speed")) {
                    AttributeInstance instance = mob.getAttribute(attribute(stat));
                    if (instance != null) instance.removeModifier(boostId(stat));
                }
                mob.setHealth(Math.min(mob.getHealth(), mob.getMaxHealth()));
                mob.setTarget(null);
                mob.getBrain().eraseMemory(MemoryModuleType.ATTACK_TARGET);
                mob.getNavigation().stop();
            }
        }
    }

    private static int setScoreboard(CommandSourceStack source, boolean on) {
        scoreboard = on;
        source.sendSuccess(() -> Component.literal("Scoreboard " + (on ? "on" : "off")), false);
        return 1;
    }

    private static void fill(List<List<Mob>> sides, List<Mob> found) {
        List<Mob> team = new ArrayList<>();
        for (Mob mob : found) {
            // lets them notice enemies that are far away
            AttributeInstance range = mob.getAttribute(Attributes.FOLLOW_RANGE);
            if (range != null && range.getBaseValue() < 128) range.setBaseValue(128);
            // stops zombies and skeletons burning in daylight
            mob.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 100, 0, false, false));
            team.add(mob);
        }
        sides.add(team);
    }

    private static void spawn(ServerLevel level, EntityType<?> type, BlockPos pos, int count) {
        for (int i = 0; i < count; i++) {
            Entity entity = type.spawn(level, pos.offset(i / 10, 0, i % 10 - Math.min(count, 10) / 2), EntitySpawnReason.COMMAND);
            if (entity instanceof Mob mob) {
                mob.setPersistenceRequired();
            } else if (entity != null) {
                entity.discard();
            }
        }
    }

    private static int end(CommandSourceStack source, boolean remove) {
        for (Fight fight : FIGHTS) {
            reset(fight);
            if (remove) fight.sides.forEach(side -> side.forEach(Entity::discard));
        }
        FIGHTS.clear();
        source.sendSuccess(() -> Component.literal(remove ? "Fighters removed." : "Fights stopped."), true);
        return 1;
    }
}
