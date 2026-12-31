package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.YieldJobSite;
import net.minecraft.world.entity.ai.goal.FollowFlockLeaderGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.gossip.GossipType;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.ReputationEventType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.fish.AbstractSchoolingFish;
import net.minecraft.world.entity.animal.fish.Cod;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.synsenetwork.vanadium.integration.Races.AREA;
import static com.synsenetwork.vanadium.integration.Races.ORIGIN;
import static com.synsenetwork.vanadium.integration.Races.RACERS;
import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Mobs that live together agree in the same instant: who gets a workstation, who leads, who asks for a golem
 * ({@link Races}).
 */
final class MobRaceChecks {
    private static final Field NEXT_START_TICK = Reflection.field(FollowFlockLeaderGoal.class, "nextStartTick");
    private static final Field SCHOOL_SIZE = Reflection.field(AbstractSchoolingFish.class, "schoolSize");
    private static final Field LEADER = Reflection.field(AbstractSchoolingFish.class, "leader");
    private static final Field CARAVAN_TAIL = Reflection.field(Llama.class, "caravanTail");

    private final ServerLevel level;
    private final Races races;

    MobRaceChecks(ServerLevel level) {
        this.level = level;
        this.races = new Races(level);
    }

    void run() {
        this.races.run(() -> {
            this.races.race("jobSites", this::jobSites);
            this.races.race("jobSiteGiverKilled", this::jobSiteGiverKilled);
            this.races.race("witnesses", this::witnesses);
            this.races.race("fishSchools", this::fishSchools);
            this.races.race("llamas", this::llamas);
            this.placeGround(Blocks.STONE);
            this.races.race("golems", this::golems);
            this.placeGround(Blocks.AIR);
        });
        System.out.println("MOB_RACE_CHECKS_PASSED");
    }

    /** Below what a round clears. A golem comes up to eight blocks away. */
    private void placeGround(Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(ORIGIN.offset(-8, -3, -8), ORIGIN.offset(7, -3, 7))) {
            this.races.place(pos, block);
        }
    }

    /**
     * Three villagers offer the workstation each walks to to one librarian who has none. The librarian gets one, and
     * the others keep theirs: a workstation that nobody remembers stays taken.
     */
    private boolean jobSites() {
        List<BlockPos> sites = List.of(ORIGIN.north(2), ORIGIN.east(2), ORIGIN.west(2));
        Villager librarian = this.librarian(sites);
        List<Villager> givers = this.races.racers(EntityTypes.VILLAGER, RACERS - 1);
        Map<Villager, BehaviorControl<Villager>> offers = new HashMap<>();
        for (int i = 0; i < givers.size(); i++) {
            offers.put(givers.get(i), this.offer(givers.get(i), sites.get(i), librarian));
        }
        List<Villager> villagers = Races.with(givers, librarian);
        this.races.together(villagers, villager -> {
            if (villager != librarian) {
                offers.get(villager).tryStart(this.level, villager, this.level.getGameTime());
            }
        });

        List<BlockPos> remembered = new ArrayList<>();
        for (Villager villager : villagers) {
            villager.getBrain().getMemory(MemoryModuleType.POTENTIAL_JOB_SITE)
                    .ifPresent(site -> remembered.add(site.pos()));
        }
        return librarian.getBrain().hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE)
                && remembered.size() == sites.size() && remembered.containsAll(sites);
    }

    /**
     * A villager is killed while it hands its workstation to a librarian who is still ticking. The dead give theirs
     * back, so either the librarian has it, or it is free.
     */
    private boolean jobSiteGiverKilled() {
        BlockPos site = ORIGIN.north(2);
        Villager librarian = this.librarian(List.of(site));
        Villager giver = this.races.create(EntityTypes.VILLAGER);
        BehaviorControl<Villager> offer = this.offer(giver, site, librarian);
        PoiManager pois = this.level.getPoiManager();
        check(pois.take(_ -> true, (_, pos) -> pos.equals(site), site, 1).isPresent(),
                "the workstation is not free");
        List<Pig> pigs = this.races.racers(EntityTypes.PIG, RACERS - 2);
        this.races.together(Races.with(pigs, giver, librarian), racer -> {
            if (racer == giver) {
                offer.tryStart(this.level, giver, this.level.getGameTime());
            } else if (racer == librarian) {
                this.races.busy();
            } else {
                giver.hurtServer(this.level, this.level.damageSources().mobAttack(racer), 100);
            }
        });
        boolean isFree = pois.getInRange(_ -> true, site, 1, PoiManager.Occupancy.HAS_SPACE).findAny().isPresent();
        return giver.isDeadOrDying()
                && isFree != librarian.getBrain().hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE);
    }

    /** A librarian without a workstation, who can walk to those at the sites. */
    private Villager librarian(List<BlockPos> sites) {
        for (BlockPos pos : BlockPos.betweenClosed(ORIGIN.offset(-3, -1, -3), ORIGIN.offset(3, -1, 3))) {
            this.races.place(pos, Blocks.STONE);
        }
        for (BlockPos site : sites) {
            this.races.place(site, Blocks.LECTERN);
        }
        Villager librarian = this.races.create(EntityTypes.VILLAGER);
        librarian.setVillagerData(librarian.getVillagerData()
                .withProfession(this.level.registryAccess(), VillagerProfession.LIBRARIAN));
        // Only who stands on something finds a path.
        librarian.setOnGround(true);
        return librarian;
    }

    private BehaviorControl<Villager> offer(Villager giver, BlockPos site, Villager receiver) {
        giver.getBrain().setMemory(MemoryModuleType.POTENTIAL_JOB_SITE, GlobalPos.of(this.level.dimension(), site));
        giver.getBrain().setMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, List.of(receiver));
        return YieldJobSite.create(0.5F);
    }

    /** A villager sees several murders in the same tick and remembers every murderer. */
    private boolean witnesses() {
        Villager witness = this.races.create(EntityTypes.VILLAGER);
        List<Pig> murderers = this.races.racers(EntityTypes.PIG);
        this.races.together(murderers, murderer ->
                this.level.onReputationEvent(ReputationEventType.VILLAGER_KILLED, murderer, witness));
        for (Pig murderer : murderers) {
            Object2IntMap<GossipType> gossips = witness.getGossips().getGossipEntries().get(murderer.getUUID());
            if (gossips == null || gossips.getInt(GossipType.MAJOR_NEGATIVE) != 25) {
                return false;
            }
        }
        return true;
    }

    /** Fish look for a school together, and then all leave. Whoever leads knows how many follow. */
    private boolean fishSchools() {
        List<Cod> shoal = this.races.racers(EntityTypes.COD);
        for (Cod fish : shoal) {
            check(this.level.addFreshEntity(fish), fish + " was not added");
        }
        Map<Mob, Goal> goals = this.races.goals(shoal, "FollowFlockLeaderGoal");
        for (Goal goal : goals.values()) {
            Reflection.set(NEXT_START_TICK, goal, 0);
        }
        this.races.together(shoal, fish -> goals.get(fish).canUse());
        boolean joined = shoal.stream().anyMatch(AbstractSchoolingFish::isFollower) && areSchoolsCounted(shoal);
        this.races.together(shoal, fish -> {
            if (fish.isFollower()) {
                goals.get(fish).stop();
            }
        });
        return joined && shoal.stream().noneMatch(AbstractSchoolingFish::isFollower) && areSchoolsCounted(shoal);
    }

    private static boolean areSchoolsCounted(List<Cod> shoal) {
        for (Cod leader : shoal) {
            long followers = shoal.stream().filter(fish -> Reflection.get(LEADER, fish) == leader).count();
            if (Reflection.<Integer>get(SCHOOL_SIZE, leader) != 1 + followers) {
                return false;
            }
        }
        return true;
    }

    /** Llamas reach the end of a caravan together: one follows its leader. */
    private boolean llamas() {
        Llama leader = this.races.create(EntityTypes.LLAMA);
        leader.setPos(leader.getX() - 4, leader.getY(), leader.getZ());
        Pig holder = this.races.create(EntityTypes.PIG);
        check(this.level.addFreshEntity(leader) && this.level.addFreshEntity(holder), "the caravan was not added");
        leader.setLeashedTo(holder, false);
        List<Llama> llamas = this.races.racers(EntityTypes.LLAMA);
        Map<Mob, Goal> goals = this.races.goals(llamas, "LlamaFollowCaravanGoal");
        this.races.together(llamas, llama -> goals.get(llama).canUse());
        List<Llama> followers = llamas.stream().filter(llama -> llama.getCaravanHead() == leader).toList();
        return followers.size() == 1 && Reflection.get(CARAVAN_TAIL, leader) == followers.getFirst();
    }

    /** Villagers all ask for a golem in the same tick: one comes, and everybody has heard of it. */
    private boolean golems() {
        List<Villager> villagers = this.races.racers(EntityTypes.VILLAGER);
        for (Villager villager : villagers) {
            villager.getBrain().setMemory(MemoryModuleType.LAST_SLEPT, this.level.getGameTime());
            check(this.level.addFreshEntity(villager), villager + " was not added");
        }
        this.races.together(villagers, villager ->
                villager.spawnGolemIfNeeded(this.level, this.level.getGameTime(), 3));
        List<IronGolem> golems = this.level.getEntitiesOfClass(IronGolem.class, AREA.inflate(8));
        for (IronGolem golem : golems) {
            golem.discard();
        }
        return golems.size() == 1 && villagers.stream().allMatch(villager ->
                villager.getBrain().hasMemoryValue(MemoryModuleType.GOLEM_DETECTED_RECENTLY));
    }
}
