package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.Container;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.ai.goal.EatBlockGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.parrot.Parrot;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.animal.turtle.Turtle;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.synsenetwork.vanadium.integration.Races.AREA;
import static com.synsenetwork.vanadium.integration.Races.ORIGIN;
import static com.synsenetwork.vanadium.integration.Races.RACERS;
import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Entities that hit, pick up, breed or carry one another in the same instant: each thing happens once ({@link Races}).
 */
final class EntityRaceChecks {
    private static final int POINTS = 40;

    /** Point by point, this takes the player longer than the pigs take for their advancements. */
    private static final int COLLECTED = 20_000;

    /** {@code adjustedTickDelay(4)} for a goal that doesn't tick every tick. */
    private static final int BITE_TICK = 2;
    private static final Field EAT_ANIMATION_TICK = Reflection.field(EatBlockGoal.class, "eatAnimationTick");
    private static final Field PARTNER = Reflection.field(BreedGoal.class, "partner");
    private static final Field LOVE_TIME = Reflection.field(BreedGoal.class, "loveTime");

    /** How many orbs of the same value an orb stands for. */
    private static final Field ORB_COUNT = Reflection.field(ExperienceOrb.class, "count");
    private static final Field DEAD = Reflection.field(LivingEntity.class, "dead");

    private static final Field WAITING_FOR_RESPAWN =
            Reflection.field(ServerGamePacketListenerImpl.class, "waitingForRespawn");

    private static final Method HIT = Reflection.method(AbstractArrow.class, "onHitEntity", EntityHitResult.class);
    private static final Method SET_IN_GROUND = Reflection.method(AbstractArrow.class, "setInGround", boolean.class);
    private static final Method MERGE = Reflection.method(ItemEntity.class, "tryToMerge", ItemEntity.class);

    private static final Method SET_LEFT_SHOULDER =
            Reflection.method(ServerPlayer.class, "setShoulderEntityLeft", CompoundTag.class);

    private static final Method SET_RIGHT_SHOULDER =
            Reflection.method(ServerPlayer.class, "setShoulderEntityRight", CompoundTag.class);

    private final ServerLevel level;
    private final Races races;

    /** The server keeps the statistics of every player it has seen, so all rounds share these. */
    private final List<ServerPlayer> archers = new ArrayList<>();

    EntityRaceChecks(ServerLevel level) {
        this.level = level;
        this.races = new Races(level);
        for (int i = 0; i < RACERS; i++) {
            this.archers.add(Fixtures.player(level, "Archer" + i));
        }
    }

    void run() {
        try (TestPlayer client = TestPlayer.joinAnswering(this.level, "Racer", Vec3.atBottomCenterOf(ORIGIN))) {
            ServerPlayer player = client.player();
            // Nobody hurts a player whose client is still loading.
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());

            this.races.run(() -> {
                this.races.race("chestMinecart", () -> this.container(EntityTypes.CHEST_MINECART));
                this.races.race("chestBoat", () -> this.container(EntityTypes.OAK_CHEST_BOAT));
                this.races.race("itemFrame", this::itemFrame);
                this.races.race("armorStand", this::armorStand);
                this.races.race("flameArrows", this::flameArrows);
                this.races.race("arrowPickup", this::arrowPickup);
                this.races.race("itemMerges", this::itemMerges);
                this.races.race("oneSword", this::oneSword);
                this.races.race("burntShulkerBox", this::burntShulkerBox);
                this.races.race("sheepGrass", this::sheepGrass);
                this.races.race("turtles", this::turtles);
                this.races.race("foxes", () -> this.offspring(EntityTypes.FOX, "FoxBreedGoal"));
                this.races.race("cows", () -> this.offspring(EntityTypes.COW, "BreedGoal"));
                this.races.race("orbs", () -> this.orbs(player));
                this.races.race("lastOneLeaves", this::lastOneLeaves);
                this.races.race("killedPickingUp", () -> this.killedPickingUp(player));
                this.races.race("parrots", () -> this.parrots(player));
                this.races.race("teams", this::teams);
                this.races.race("rewards", () -> this.rewards(player));
                this.races.race("dismount", this::dismount);
                this.races.race("minecarts", this::minecarts);
                this.races.race("hoppers", this::hoppers);
                this.races.race("burningShulkerBox", () -> this.burningShulkerBox(player));
                this.races.race("parrotKilled", () -> this.parrotKilled(player));
                this.races.race("beacons", () -> this.beacons(player));
            });
        }

        System.out.println("ENTITY_RACE_CHECKS_PASSED");
    }

    /** All hit it hard enough to break it. */
    private <T extends Entity & Container> boolean container(EntityType<T> type) {
        T vehicle = this.races.create(type);
        vehicle.setItem(0, new ItemStack(Items.STONE, 5));
        check(this.level.addFreshEntity(vehicle), vehicle + " was not added");
        this.races.together(this.races.racers(EntityTypes.PIG), pig ->
                vehicle.hurtServer(this.level, this.level.damageSources().mobAttack(pig), 100));
        return vehicle.isRemoved() && this.races.dropped(Items.STONE) == 5 && this.races.dropped() == 6;
    }

    /** The first hit takes the item out, the second breaks the frame. */
    private boolean itemFrame() {
        this.races.place(ORIGIN.south(), Blocks.STONE);
        ItemFrame frame = new ItemFrame(this.level, ORIGIN, Direction.NORTH);
        frame.setItem(new ItemStack(Items.DIAMOND));
        check(this.level.addFreshEntity(frame), "the frame was not added");
        this.races.together(this.races.racers(EntityTypes.PIG), pig ->
                frame.hurtServer(this.level, this.level.damageSources().mobAttack(pig), 1));
        return frame.isRemoved() && this.races.dropped(Items.DIAMOND) == 1
                && this.races.dropped(Items.ITEM_FRAME) == 1;
    }

    private boolean armorStand() {
        ArmorStand stand = this.races.create(EntityTypes.ARMOR_STAND);
        stand.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
        check(this.level.addFreshEntity(stand), "the armour stand was not added");
        this.races.together(this.races.racers(EntityTypes.PIG), pig ->
                stand.hurtServer(this.level, this.level.damageSources().explosion(pig, pig), 1));
        return stand.isRemoved() && this.races.dropped() == 1;
    }

    /** The first to hit hurts and ignites it, the others do nothing. */
    private boolean flameArrows() {
        Pig target = this.races.create(EntityTypes.PIG);
        Zombie shooter = this.races.create(EntityTypes.ZOMBIE);
        List<Arrow> arrows = this.races.racers(EntityTypes.ARROW);
        for (Arrow arrow : arrows) {
            arrow.setOwner(shooter);
            arrow.setDeltaMovement(2, 0, 0);
            arrow.igniteForSeconds(5);
        }
        this.races.together(arrows, arrow -> Reflection.call(HIT, arrow, new EntityHitResult(target)));
        return target.isOnFire() && target.getHealth() < target.getMaxHealth()
                && arrows.stream().filter(Entity::isRemoved).count() == 1;
    }

    private boolean arrowPickup() {
        Arrow arrow = this.races.create(EntityTypes.ARROW);
        arrow.pickup = AbstractArrow.Pickup.ALLOWED;
        Reflection.call(SET_IN_GROUND, arrow, true);
        this.races.together(this.archers, arrow::playerTouch);

        int pickedUp = 0;
        for (ServerPlayer archer : this.archers) {
            pickedUp += archer.getInventory().countItem(Items.ARROW);
            archer.getInventory().clearContent();
        }
        return pickedUp == 1 && arrow.isRemoved();
    }

    /** Each stack merges with both its neighbours, which do the same the other way round. */
    private boolean itemMerges() {
        List<ItemEntity> items = this.races.racers(EntityTypes.ITEM);
        for (ItemEntity item : items) {
            item.setItem(new ItemStack(Items.STONE, 16));
        }
        this.races.together(items, item -> {
            int index = items.indexOf(item);
            Reflection.call(MERGE, item, items.get((index + 1) % RACERS));
            Reflection.call(MERGE, item, items.get((index + RACERS - 1) % RACERS));
        });

        List<ItemEntity> left = items.stream().filter(item -> !item.isRemoved()).toList();
        return left.size() < RACERS && left.stream().mapToInt(item -> item.getItem().getCount()).sum() == 16 * RACERS;
    }

    private boolean oneSword() {
        ItemEntity sword = new ItemEntity(this.level, ORIGIN.getX() + 0.5, ORIGIN.getY(), ORIGIN.getZ() + 0.5,
                new ItemStack(Items.IRON_SWORD));
        check(this.level.addFreshEntity(sword), "the sword was not added");
        List<Zombie> zombies = this.looters();
        this.races.together(zombies, Zombie::aiStep);
        return sword.isRemoved()
                && zombies.stream().filter(zombie -> zombie.getMainHandItem().is(Items.IRON_SWORD)).count() == 1;
    }

    private List<Zombie> looters() {
        List<Zombie> zombies = this.races.racers(EntityTypes.ZOMBIE);
        for (Zombie zombie : zombies) {
            zombie.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
            zombie.setCanPickUpLoot(true);
        }
        return zombies;
    }

    /**
     * It burns while zombies reach for it: one of them has it whole, or what it held falls out, which they may pick up.
     */
    private boolean burntShulkerBox() {
        ItemEntity item = new ItemEntity(this.level, ORIGIN.getX() + 0.5, ORIGIN.getY(), ORIGIN.getZ() + 0.5,
                boxOfFiveStones());
        check(this.level.addFreshEntity(item), "the shulker box was not added");
        List<Zombie> zombies = this.looters();
        this.races.together(zombies, zombie -> {
            if (zombies.indexOf(zombie) < 2) {
                item.hurtServer(this.level, this.level.damageSources().onFire(), 100);
            } else {
                zombie.aiStep();
            }
        });

        int held = 0;
        for (Zombie zombie : zombies) {
            ItemStack stack = zombie.getMainHandItem();
            held += stack.is(Items.SHULKER_BOX) ? 5 : stack.getCount();
        }
        return item.isRemoved() && this.races.dropped(Items.STONE) + held == 5;
    }

    private static ItemStack boxOfFiveStones() {
        ItemStack box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER,
                ItemContainerContents.fromItems(List.of(new ItemStack(Items.STONE, 5))));
        return box;
    }

    private boolean sheepGrass() {
        this.races.place(ORIGIN.below(), Blocks.GRASS_BLOCK);
        List<Sheep> flock = this.races.racers(EntityTypes.SHEEP);
        Map<Mob, Goal> goals = this.races.goals(flock, "EatBlockGoal");
        for (Sheep sheep : flock) {
            sheep.setSheared(true);
            // The next tick bites.
            Reflection.set(EAT_ANIMATION_TICK, goals.get(sheep), BITE_TICK + 1);
        }
        this.races.together(flock, sheep -> goals.get(sheep).tick());
        return flock.stream().filter(sheep -> !sheep.isSheared()).count() == 1
                && this.level.getBlockState(ORIGIN.below()).is(Blocks.DIRT);
    }

    /** Of each pair one lays the eggs. */
    private boolean turtles() {
        List<Turtle> turtles = this.races.racers(EntityTypes.TURTLE);
        this.breed(turtles, "TurtleBreedGoal");
        for (int i = 0; i < RACERS; i += 2) {
            if (turtles.get(i).hasEgg() == turtles.get(i + 1).hasEgg()) {
                return false;
            }
        }

        int orbs = 0;
        for (ExperienceOrb orb : this.level.getEntitiesOfClass(ExperienceOrb.class, AREA)) {
            orbs += Reflection.<Integer>get(ORB_COUNT, orb);
        }
        return orbs == 2;
    }

    private <T extends Animal> boolean offspring(EntityType<T> type, String goalName) {
        this.breed(this.races.racers(type), goalName);
        return this.level.getEntitiesOfClass(Animal.class, AREA).size() == 2;
    }

    /** Two pairs, in which both have waited long enough. */
    private void breed(List<? extends Animal> animals, String goalName) {
        Map<Mob, Goal> goals = this.races.goals(animals, goalName);
        for (int i = 0; i < animals.size(); i += 2) {
            this.pair(goals, animals.get(i), animals.get(i + 1));
            this.pair(goals, animals.get(i + 1), animals.get(i));
        }
        this.races.together(animals, animal -> goals.get(animal).tick());
    }

    private void pair(Map<Mob, Goal> goals, Animal animal, Animal partner) {
        animal.setInLoveTime(600);
        Reflection.set(PARTNER, goals.get(animal), partner);
        Reflection.set(LOVE_TIME, goals.get(animal), 60);
    }

    /** Some points are added to an orb that lies there while the player picks it up. */
    private boolean orbs(ServerPlayer player) {
        int before = player.totalExperience;
        Vec3 spot = player.position();
        List<Pig> pigs = this.races.racers(EntityTypes.PIG, RACERS - 1);
        this.races.together(Races.with(pigs, player), racer -> {
            for (int i = 0; i < POINTS; i++) {
                if (racer == player) {
                    this.pickUpOrb(player);
                } else {
                    ExperienceOrb.award(this.level, spot, 1);
                }
            }
        });

        int left = 0;
        for (ExperienceOrb orb : this.level.getEntitiesOfClass(ExperienceOrb.class, AREA)) {
            left += Reflection.<Integer>get(ORB_COUNT, orb) * orb.getValue();
        }
        return player.totalExperience - before + left == POINTS * pigs.size();
    }

    private void pickUpOrb(ServerPlayer player) {
        player.takeXpDelay = 0;
        List<ExperienceOrb> orbs = this.level.getEntitiesOfClass(ExperienceOrb.class, AREA);
        if (!orbs.isEmpty()) {
            orbs.getFirst().playerTouch(player);
        }
    }

    /** Stones are dropped in a section that its last entity just leaves, and the section with it. */
    private boolean lastOneLeaves() {
        // The highest section below the player's.
        Vec3 spot = new Vec3(ORIGIN.getX() + 0.5, AREA.minY - 0.1, ORIGIN.getZ() + 0.5);
        Pig last = this.races.create(EntityTypes.PIG);
        last.setPos(spot);
        check(this.level.addFreshEntity(last), "the pig was not added");
        List<Pig> pigs = this.races.racers(EntityTypes.PIG);
        this.races.together(pigs, pig -> {
            if (pig == pigs.getFirst()) {
                last.discard();
            } else {
                this.level.addFreshEntity(
                        new ItemEntity(this.level, spot.x, spot.y, spot.z, new ItemStack(Items.STONE)));
            }
        });
        return last.isRemoved() && this.races.dropped(Items.STONE) == RACERS - 1;
    }

    /**
     * What the dead leave behind and what they were just picking up lies on the ground: what they still have is lost
     * with them.
     */
    private boolean killedPickingUp(ServerPlayer player) {
        player.getInventory().clearContent();
        player.getInventory().add(new ItemStack(Items.STONE, 7));
        ItemEntity item = new ItemEntity(this.level, player.getX(), player.getY(), player.getZ(),
                new ItemStack(Items.STONE, 5));
        item.setNoPickUpDelay();
        check(this.level.addFreshEntity(item), "the item was not added");
        List<Pig> pigs = this.races.racers(EntityTypes.PIG, RACERS - 1);
        this.races.together(Races.with(pigs, player), racer -> {
            if (racer == player) {
                item.playerTouch(player);
            } else {
                player.hurtServer(this.level, this.level.damageSources().mobAttack(racer), 1000);
            }
        });
        boolean isDead = player.isDeadOrDying();

        // As if they had not died.
        Reflection.set(DEAD, player, false);
        Reflection.set(WAITING_FOR_RESPAWN, player.connection, false);
        player.setHealth(player.getMaxHealth());
        player.deathTime = 0;
        player.damageCooldownTime = 0;
        return isDead && this.races.dropped(Items.STONE) == 12;
    }

    private boolean parrots(ServerPlayer player) {
        player.setOnGround(true);
        clearShoulders(player);
        List<Parrot> parrots = this.races.racers(EntityTypes.PARROT);
        this.races.together(parrots, parrot -> parrot.setEntityOnShoulder(player));
        Optional<int[]> left = player.getShoulderEntityLeft().getIntArray("UUID");
        Optional<int[]> right = player.getShoulderEntityRight().getIntArray("UUID");
        clearShoulders(player);
        return parrots.stream().filter(Entity::isRemoved).count() == 2
                && left.isPresent() && right.isPresent() && !Arrays.equals(left.get(), right.get());
    }

    private static void clearShoulders(ServerPlayer player) {
        Reflection.call(SET_LEFT_SHOULDER, player, new CompoundTag());
        Reflection.call(SET_RIGHT_SHOULDER, player, new CompoundTag());
    }

    private boolean teams(int round) {
        Scoreboard scoreboard = this.level.getScoreboard();
        PlayerTeam team = Objects.requireNonNullElseGet(scoreboard.getPlayerTeam("racers"),
                () -> scoreboard.addPlayerTeam("racers"));
        List<Pig> pigs = this.races.racers(EntityTypes.PIG);
        this.races.together(pigs, pig -> scoreboard.addPlayerToTeam(round + "-" + pigs.indexOf(pig), team));
        boolean joined = team.getPlayers().size() == RACERS;
        for (int i = 0; i < RACERS; i++) {
            joined &= scoreboard.getPlayersTeam(round + "-" + i) == team;
        }
        this.races.together(pigs, pig -> scoreboard.removePlayerFromTeam(round + "-" + pigs.indexOf(pig), team));
        return joined && team.getPlayers().isEmpty();
    }

    /**
     * Pigs each complete one of the player's advancements, as an arrow does that kills something. The player collects
     * experience and completes one too. They get all the experience, and nobody waits for them who holds their
     * advancements.
     */
    private boolean rewards(ServerPlayer player) {
        List<LivingEntity> racers = Races.with(this.races.racers(EntityTypes.PIG, RACERS - 1), player);
        List<AdvancementHolder> rewarding = this.level.getServer().getAdvancements().getAllAdvancements().stream()
                .filter(advancement -> advancement.value().rewards().experience() > 0).limit(RACERS).toList();
        PlayerAdvancements advancements = player.getAdvancements();
        player.totalExperience = 0;
        player.experienceLevel = 0;
        player.experienceProgress = 0;
        this.level.getGameRules().set(GameRules.SHOW_ADVANCEMENT_MESSAGES, false, this.level.getServer());
        this.races.together(racers, racer -> {
            if (racer == player) {
                for (int i = 0; i < COLLECTED; i++) {
                    player.giveExperiencePoints(1);
                }
            }
            AdvancementHolder advancement = rewarding.get(racers.indexOf(racer));
            for (String criterion : advancement.value().criteria().keySet()) {
                advancements.award(advancement, criterion);
            }
        });
        this.level.getGameRules().set(GameRules.SHOW_ADVANCEMENT_MESSAGES, true, this.level.getServer());

        boolean areDone = true;
        int points = COLLECTED;
        for (AdvancementHolder advancement : rewarding) {
            areDone &= advancements.getOrStartProgress(advancement).isDone();
            points += advancement.value().rewards().experience();
            for (String criterion : advancement.value().criteria().keySet()) {
                advancements.revoke(advancement, criterion);
            }
        }
        return areDone && player.totalExperience == points;
    }

    /** A pig leaves its boat while others pull it out and the boat breaks. */
    private boolean dismount() {
        Boat boat = this.races.create(EntityTypes.OAK_BOAT);
        check(this.level.addFreshEntity(boat), "the boat was not added");
        List<Pig> pigs = this.races.racers(EntityTypes.PIG);
        Pig passenger = pigs.getFirst();
        Pig attacker = pigs.get(1);
        check(passenger.startRiding(boat, true, false), "the pig cannot ride");
        this.races.together(pigs, pig -> {
            if (pig == attacker) {
                boat.hurtServer(this.level, this.level.damageSources().mobAttack(attacker), 100);
            } else {
                passenger.stopRiding();
            }
        });
        return boat.isRemoved() && boat.getPassengers().isEmpty() && passenger.getVehicle() == null
                && this.races.dropped() == 1;
    }

    /**
     * Two pairs of minecarts that touch and share their speed: each of a pair pushes the other, one after the other.
     */
    private boolean minecarts() {
        List<Minecart> firstBegins = this.collidingMinecarts();
        firstBegins.getFirst().push(firstBegins.getLast());
        firstBegins.getLast().push(firstBegins.getFirst());
        List<Minecart> lastBegins = this.collidingMinecarts();
        lastBegins.getLast().push(lastBegins.getFirst());
        lastBegins.getFirst().push(lastBegins.getLast());
        List<List<Vec3>> inTurn = List.of(speeds(firstBegins), speeds(lastBegins));

        List<List<Minecart>> pairs = new ArrayList<>();
        Map<Minecart, Minecart> others = new HashMap<>();
        for (int i = 0; i < RACERS / 2; i++) {
            List<Minecart> pair = this.collidingMinecarts();
            pairs.add(pair);
            others.put(pair.getFirst(), pair.getLast());
            others.put(pair.getLast(), pair.getFirst());
        }
        this.races.together(List.copyOf(others.keySet()), minecart -> minecart.push(others.get(minecart)));
        return pairs.stream().allMatch(pair -> inTurn.contains(speeds(pair)));
    }

    private List<Minecart> collidingMinecarts() {
        List<Minecart> pair = this.races.racers(EntityTypes.MINECART, 2);
        Minecart first = pair.getFirst();
        Minecart second = pair.getLast();
        second.setPos(first.getX() + 0.75, first.getY(), first.getZ());
        first.setDeltaMovement(0.4, 0, 0);
        second.setDeltaMovement(-0.1, 0, 0);
        return pair;
    }

    private static List<Vec3> speeds(List<Minecart> pair) {
        return List.of(pair.getFirst().getDeltaMovement(), pair.getLast().getDeltaMovement());
    }

    /**
     * Four full hoppers lead into a chest with one free slot. An item lies in each, whose tick has the hopper pass a
     * stone on.
     */
    private boolean hoppers() {
        this.races.place(ORIGIN, Blocks.CHEST);
        ChestBlockEntity chest = Objects.requireNonNull((ChestBlockEntity) this.level.getBlockEntity(ORIGIN));
        for (int slot = 1; slot < chest.getContainerSize(); slot++) {
            chest.setItem(slot, new ItemStack(Items.STONE, 64));
        }
        Map<ItemEntity, HopperBlockEntity> hoppers = new HashMap<>();
        for (Direction side : Direction.Plane.HORIZONTAL) {
            BlockPos pos = ORIGIN.relative(side);
            this.races.place(pos, Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, side.getOpposite()));
            HopperBlockEntity hopper = Objects.requireNonNull((HopperBlockEntity) this.level.getBlockEntity(pos));
            for (int slot = 0; slot < hopper.getContainerSize(); slot++) {
                hopper.setItem(slot, new ItemStack(Items.STONE, 64));
            }
            hoppers.put(new ItemEntity(this.level, pos.getX() + 0.5, pos.getY() + 0.75, pos.getZ() + 0.5,
                    new ItemStack(Items.STONE)), hopper);
        }

        this.races.together(List.copyOf(hoppers.keySet()), item -> {
            HopperBlockEntity hopper = hoppers.get(item);
            HopperBlockEntity.entityInside(this.level, hopper.getBlockPos(), hopper.getBlockState(), item, hopper);
        });
        for (HopperBlockEntity hopper : hoppers.values()) {
            for (int slot = 0; slot < hopper.getContainerSize(); slot++) {
                if (hopper.getItem(slot).getCount() != 64) {
                    return false;
                }
            }
        }
        return chest.getItem(0).getCount() == RACERS && hoppers.keySet().stream().allMatch(Entity::isRemoved);
    }

    /**
     * It burns in its own tick, near a sculk catalyst, while a player picks it up. What it holds is there once: in the
     * box or on the ground.
     */
    private boolean burningShulkerBox(ServerPlayer player) {
        this.races.place(ORIGIN.below(2), Blocks.SCULK_CATALYST);
        player.getInventory().clearContent();
        ItemEntity item = new ItemEntity(this.level, player.getX(), player.getY(), player.getZ(), boxOfFiveStones());
        item.setNoPickUpDelay();
        check(this.level.addFreshEntity(item), "the shulker box was not added");
        List<Pig> pigs = this.races.racers(EntityTypes.PIG, RACERS - 2);
        this.races.together(Races.with(pigs, item, player), racer -> {
            if (racer == item) {
                item.hurtServer(this.level, this.level.damageSources().onFire(), 100);
                return;
            }
            if (racer == player) {
                item.playerTouch(player);
                return;
            }

            // Others change blocks meanwhile, for which everybody waits who wants to do so too.
            for (int i = 0; i < 4; i++) {
                this.level.setBlock(ORIGIN.offset(3, i, pigs.indexOf(racer)), Blocks.STONE.defaultBlockState(),
                        Block.UPDATE_ALL);
            }
        });
        int pickedUp = player.getInventory().countItem(Items.SHULKER_BOX);
        player.getInventory().clearContent();
        return item.isRemoved() && this.races.dropped(Items.STONE) + 5 * pickedUp == 5;
    }

    /** A parrot is killed while it lands on a player who is still ticking: it is dead, or sits on the shoulder. */
    private boolean parrotKilled(ServerPlayer player) {
        player.setOnGround(true);
        clearShoulders(player);
        Parrot parrot = this.races.create(EntityTypes.PARROT);
        List<Pig> pigs = this.races.racers(EntityTypes.PIG, RACERS - 2);
        this.races.together(Races.with(pigs, parrot, player), racer -> {
            if (racer == parrot) {
                parrot.setEntityOnShoulder(player);
            } else if (racer == player) {
                this.races.busy();
            } else {
                parrot.hurtServer(this.level, this.level.damageSources().mobAttack(racer), 100);
            }
        });
        boolean hasLanded = !player.getShoulderEntityLeft().isEmpty();
        clearShoulders(player);
        return hasLanded != parrot.isDeadOrDying();
    }

    /** Beacons in several regions give one player an effect, each a longer one than the last. */
    private boolean beacons(ServerPlayer player) {
        player.removeAllEffects();
        this.races.inRegions(beacon -> {
            for (int i = 0; i < POINTS; i++) {
                player.addEffect(new MobEffectInstance(MobEffects.HASTE, 100 + i * RACERS + beacon));
            }
        });
        MobEffectInstance haste = player.getEffect(MobEffects.HASTE);
        boolean isLongest = haste != null && haste.getDuration() == 100 + POINTS * RACERS - 1;
        AttributeInstance attackSpeed = Objects.requireNonNull(player.getAttribute(Attributes.ATTACK_SPEED),
                "players have no attack speed");
        int modifiers = attackSpeed.getModifiers().size();
        player.removeAllEffects();
        return isLongest && modifiers == 1;
    }
}
