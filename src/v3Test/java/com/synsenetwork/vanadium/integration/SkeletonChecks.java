package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.EntitySpawned;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.HostileTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Skeletons hunt a connected player in a dark room at negative coordinates, and two other clients watch. While one
 * skeleton's turn is held on its worker, another moves and shoots by its own turns. Then the server thread stands still
 * until a turn has asked for a shot, and the shot has become impossible by the time it goes on: behind a wall, without
 * the bow, and after the skeleton's death. Vanilla gets the skeleton for a helmet and for daylight, and shoots no
 * sooner for it. Another one loses its turns while it draws, out of ticking range and on a vehicle. It lowers its bow,
 * and gets turns again.
 */
final class SkeletonChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. */
    private static final Vec3 PREY = new Vec3(-38.5, 0, 48.5);
    private static final Vec3 SHOOTER = new Vec3(-26.5, 0, 48.5);
    private static final Vec3 HELD = new Vec3(-26.5, 0, 43.5);
    private static final Vec3 INTERRUPTED = new Vec3(-26.5, 0, 53.5);

    /** Where no chunk is loaded. */
    private static final Vec3 AWAY = new Vec3(100_000.5, 0, 53.5);
    private static final List<Vec3> OBSERVERS = List.of(new Vec3(-32.5, 0, 56.5), new Vec3(-30.5, 0, 56.5));

    /** The corners of a room without skylight, walls and ceiling included. In blocks from the floor. */
    private static final BlockPos ROOM_START = new BlockPos(-44, 0, 38);
    private static final BlockPos ROOM_END = new BlockPos(-20, 5, 60);

    /** Of the wall around the prey, above its eyes. */
    private static final int WALL_HEIGHT = 3;

    /** More than could be told from the rounding of a client's positions. In blocks. */
    private static final double MIN_MOVE = 0.5;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    /** Vanilla's, from the beginning of a draw to its arrow. */
    private static final int DRAW_TICKS = 20;

    /** Vanilla's shortest time between two arrows is 40. Without the rest of its wait the goal would need only 21. */
    private static final int MIN_HANDOFF_TICKS = 30;

    /** From one shot of the turns to the next, on any difficulty: vanilla's shortest wait, and the draw. */
    private static final int MIN_SHOT_SLOTS = 20 + DRAW_TICKS;

    /** The second one needs the wait and another draw. */
    private static final int ARROWS = 2;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_skeleton_checks", "release");

    /**
     * An arrow of one of the skeletons, in the tick in which it comes into the level.
     *
     * @param time    the level's game time
     * @param adopted whether the skeleton had turns of its own
     * @param slot    of the turn that asked for it, if the skeleton had turns
     */
    private record Shot(Skeleton skeleton, AbstractArrow arrow, long time, boolean adopted, long slot) {
    }

    /** A client that watches, and what to give back to its player. */
    private record Observer(TestClient client, ServerPlayer player, Vec3 home, boolean invulnerable, long mark) {
        /** The first such observation since the checks began, or null. */
        private <T extends Observation> @Nullable T find(Class<T> type, Predicate<T> wanted) {
            this.client.view().checkConnected();
            return this.client.view().find(this.mark, type, wanted);
        }
    }

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final int groundY;
    private final HostileTrace trace;
    private final Skeleton shooter;
    private final Skeleton held;

    /** Vanilla never has prey for it, so its goal neither ends a draw nor changes the wait. */
    private final Skeleton interrupted;
    private final List<Skeleton> skeletons;
    private final HeldMobTurn heldTurn;
    private final List<Shot> shots = new ArrayList<>();

    /** How often an arrow has got to the prey. None of them hurts. */
    private int hits;

    /** From {@link #begin} on. */
    private List<Observer> observers = List.of();
    private TestClient hunted;

    /** From the step that places the hunted player on. */
    private ServerPlayer prey;

    /** How many arrows there were when the steps last began to count. */
    private int shotsBefore;

    /** The slot in which the interrupted skeleton's turns asked for the shot that must not happen. */
    private long lostShot;

    /** What the interrupted skeleton rides on. */
    private Entity stand;

    SkeletonChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.trace = new HostileTrace(this.simulation());
        this.shooter = this.createSkeleton(SHOOTER);
        this.held = this.createSkeleton(HELD);
        this.interrupted = this.createSkeleton(INTERRUPTED);
        this.skeletons = List.of(this.shooter, this.held, this.interrupted);
        this.heldTurn = new HeldMobTurn(this.held.getUUID());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.heldTurn.release());
        ServerEntityEvents.ENTITY_LOAD.register((entity, _) -> this.noteArrow(entity));
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((victim, source, _) ->
                !this.noteHit(victim, source.getEntity()));
    }

    private Skeleton createSkeleton(Vec3 spot) {
        Skeleton skeleton = Objects.requireNonNull(
                EntityTypes.SKELETON.create(this.level, EntitySpawnReason.COMMAND));
        skeleton.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
        skeleton.snapTo(this.onGround(spot), 0, 0);
        return skeleton;
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
    }

    /** After the steps of {@link IndependenceChecks}, whose clients it uses and brings back. */
    void schedule(TickedChecks checks) {
        checks.then("skeletons: place the observers and connect their prey", this::begin);
        checks.await("skeletons: the prey is in the game", LIMIT, () -> {
            this.hunted.view().checkConnected();
            return this.hunted.view().status() == ClientView.Status.READY;
        });
        checks.then("skeletons: place the prey", () -> {
            this.prey = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName("Targeted"), "no prey");
            this.teleport(this.prey, this.onGround(PREY));
        });
        checks.await("skeletons: everyone is there and the chunks tick", LIMIT, () ->
                this.observersAreAt(OBSERVERS.stream().map(this::onGround).toList())
                        && isAt(this.hunted, this.prey, this.onGround(PREY))
                        && this.level.isPositionEntityTicking(ROOM_START.above(this.groundY))
                        && this.level.isPositionEntityTicking(ROOM_END.above(this.groundY)));
        checks.then("skeletons: build a room", () -> this.fillRoom(Blocks.STONE));
        checks.await("skeletons: no skylight gets in", LIMIT, () -> Stream.of(PREY, SHOOTER, HELD).allMatch(spot ->
                this.level.getBrightness(LightLayer.SKY, BlockPos.containing(this.onGround(spot)).above()) == 0));

        this.scheduleHeldTurn(checks);
        this.scheduleHandback(checks);
        this.scheduleLateShots(checks);
        this.scheduleLeftRange(checks);
        this.scheduleRide(checks);
        this.scheduleDaylight(checks);
        this.scheduleEnd(checks);
    }

    /** A skeleton whose turn is stuck keeps no other from moving and shooting. */
    private void scheduleHeldTurn(TickedChecks checks) {
        checks.then("skeletons: add one whose turn will be held", () -> {
            this.heldTurn.install(this.level);
            check(this.level.addFreshEntity(this.held), "the skeleton was not added");
        });
        checks.await("skeletons: its turn is held", LIMIT, () -> this.heldTurn.held() != null);
        checks.then("skeletons: add another one", () -> {
            check(this.shots.stream().noneMatch(Shot::adopted), "a skeleton shot before its first move");
            this.shotsBefore = this.shots.size();
            check(this.level.addFreshEntity(this.shooter), "the other skeleton was not added");
        });
        checks.await("skeletons: the other one moves and shoots, and the observers see both", LIMIT, () -> {
            this.checkHeld();
            Vec3 start = this.onGround(SHOOTER);
            return this.shotsOf(this.shooter, true).size() >= ARROWS && this.hits > 0
                    && this.heldTurn.turns(this.shooter.getUUID()) > 0
                    && this.observers.stream().allMatch(observer -> findMove(observer, this.shooter, move ->
                            move.position().distanceTo(start) >= MIN_MOVE) != null
                            && this.sawArrow(observer, this.shotsOf(this.shooter, true).getFirst()));
        });
        checks.then("skeletons: release the held turn", () -> {
            this.checkHeld();
            this.heldTurn.release();
        });
        checks.await("skeletons: the released one shoots, too", LIMIT, () ->
                !this.shotsOf(this.held, true).isEmpty());
    }

    /** The turns know no helmets. The wait between two arrows goes along to vanilla's goal. */
    private void scheduleHandback(TickedChecks checks) {
        this.awaitShot(checks, "before the handback");
        checks.then("skeletons: give the shooter a helmet", () -> {
            this.shotsBefore = this.shots.size();
            this.shooter.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET));
        });
        checks.await("skeletons: the shooter shoots for vanilla", LIMIT, () -> {
            check(this.shotsOf(this.shooter, true).isEmpty(), "the shooter shot for its turns with a helmet");
            return !this.shotsOf(this.shooter, false).isEmpty();
        });
        checks.then("skeletons: it waited as long, and loses the helmet", () -> {
            check(!this.trace.isAdopted(this.shooter), "a skeleton with a helmet has turns");
            Shot first = this.shotsOf(this.shooter, false).getFirst();
            Shot last = this.shots.subList(0, this.shotsBefore).stream()
                    .filter(shot -> shot.skeleton == this.shooter).toList().getLast();
            check(first.time - last.time >= MIN_HANDOFF_TICKS,
                    () -> "vanilla shot " + (first.time - last.time) + " ticks after the turns");
            this.shooter.setItemSlot(EquipmentSlot.HEAD, ItemStack.EMPTY);
        });
        this.awaitShot(checks, "after the handback");
    }

    /** What a turn has asked for, and the live world no longer allows, never happens. */
    private void scheduleLateShots(TickedChecks checks) {
        this.scheduleLateShot(checks, "a wall around the prey", () -> this.fillWall(Blocks.STONE));
        checks.then("skeletons: take the wall away", () -> this.fillWall(Blocks.AIR));
        this.awaitShot(checks, "without the wall");

        this.scheduleLateShot(checks, "a sword instead of the bow", () ->
                this.shooter.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD)));
        checks.then("skeletons: vanilla has the one with the sword, which gets its bow back", () -> {
            check(!this.trace.isAdopted(this.shooter), "a skeleton with a sword has turns");
            check(!this.shooter.isUsingItem(), "the skeleton still draws its bow");
            this.shooter.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
        });
        this.awaitShot(checks, "with the bow again");

        this.scheduleLateShot(checks, "the skeleton's death", () -> this.shooter.kill(this.level));
        checks.await("skeletons: the dead one is gone", LIMIT, () -> {
            check(!this.trace.isAdopted(this.shooter), "a dead skeleton has turns");
            return this.shooter.isRemoved();
        });
        checks.then("skeletons: it shot nobody after its death", () ->
                check(this.shotsOf(this.shooter).isEmpty(), "a dead skeleton shot"));
    }

    /**
     * The server thread has shown the draw, and then stands still until the turns have asked for the shot. So only what
     * changes before it goes on can keep the arrow back.
     */
    private void scheduleLateShot(TickedChecks checks, String change, Runnable apply) {
        checks.await("skeletons: a shot comes too late after " + change, LIMIT, () -> {
            if (!this.trace.isAdopted(this.shooter) || !this.shooter.isUsingItem()
                    || !this.trace.isDrawing(this.shooter)) {
                return false;
            }
            Threads.await(() -> this.trace.hasOpenShot(this.shooter), "no turn asked for the shot");
            check(this.shooter.hasLineOfSight(this.prey), "the shot was impossible already");
            this.shotsBefore = this.shots.size();
            apply.run();
            return true;
        });
        // A tick later.
        checks.then("skeletons: there was no arrow after " + change, () -> {
            check(this.shotsOf(this.shooter).isEmpty(), "a shot that came too late brought an arrow");
            check(!this.trace.isAdopted(this.shooter) || !this.trace.hasOpenShot(this.shooter),
                    "nobody has looked at the shot");
        });
    }

    /**
     * A skeleton leaves ticking range after a turn has asked for a shot, and comes back before its next tick. The shot
     * is lost, the bow goes down without prey, and the wait after the shot goes along to the next turns.
     */
    private void scheduleLeftRange(TickedChecks checks) {
        checks.then("skeletons: add another one that finds no prey", () -> {
            this.prey.setPermanentlyInvulnerable(true);
            check(this.level.addFreshEntity(this.interrupted), "the skeleton was not added");
        });
        checks.await("skeletons: it has turns", LIMIT, () -> this.trace.isAdopted(this.interrupted));
        checks.then("skeletons: show it the prey", () -> this.prey.setPermanentlyInvulnerable(false));
        checks.await("skeletons: it leaves ticking range before its shot, and comes back", LIMIT, () -> {
            if (!this.interruptedDraws()) {
                return false;
            }
            Threads.await(() -> this.trace.hasOpenShot(this.interrupted), "no turn asked for the shot");
            this.lostShot = this.trace.askedShot(this.interrupted);
            this.hidePrey();

            Vec3 home = this.interrupted.position();
            Vec3 away = this.onGround(AWAY);
            this.interrupted.setPos(away);
            check(!this.trace.isAdopted(this.interrupted), "a skeleton out of ticking range has turns");
            check(this.interrupted.position().equals(away), "the end of its turns moved the skeleton");
            check(this.interrupted.isUsingItem(), "the bow was lowered, and heard, inside the level's callback");
            this.interrupted.setPos(home);
            return true;
        });
        this.awaitReturn(checks, "from out of range");
        checks.then("skeletons: it waited as long as after an arrow", () -> {
            Shot first = this.shotsOf(this.interrupted).getFirst();
            check(first.slot - this.lostShot >= MIN_SHOT_SLOTS,
                    () -> "it shot " + (first.slot - this.lostShot) + " slots after the lost shot");
        });
    }

    /** A rider has no turns, and doesn't go on with their draw. */
    private void scheduleRide(TickedChecks checks) {
        checks.await("skeletons: put it on a stand while it draws", LIMIT, () -> {
            if (!this.interruptedDraws()) {
                return false;
            }
            this.hidePrey();
            this.stand = Objects.requireNonNull(
                    EntityTypes.ARMOR_STAND.create(this.level, EntitySpawnReason.COMMAND));
            this.stand.snapTo(this.interrupted.position(), 0, 0);
            check(this.level.addFreshEntity(this.stand), "the stand was not added");
            check(this.interrupted.startRiding(this.stand, true, false), "the skeleton does not ride");
            return true;
        });
        checks.await("skeletons: its rider tick ends the independent draw", LIMIT, () ->
                !this.trace.isAdopted(this.interrupted));
        checks.then("skeletons: it rides with its bow lowered, and loses the stand", () -> {
            check(this.interrupted.getVehicle() == this.stand, "the skeleton fell off");
            check(!this.trace.isAdopted(this.interrupted), "a rider has turns");
            check(!this.interrupted.isUsingItem(), "a rider still draws the bow of its turns");
            this.stand.discard();
        });
        this.awaitReturn(checks, "from the stand");
        checks.then("skeletons: take it away", this.interrupted::discard);
    }

    private boolean interruptedDraws() {
        return this.trace.isAdopted(this.interrupted) && this.interrupted.isUsingItem()
                && this.trace.isDrawing(this.interrupted);
    }

    /** From here on no arrow is right, neither the turns' nor vanilla's. */
    private void hidePrey() {
        this.prey.setPermanentlyInvulnerable(true);
        this.interrupted.setTarget(null);
        this.shotsBefore = this.shots.size();
    }

    /** One that still drew its bow would never get turns again. */
    private void awaitReturn(TickedChecks checks, String from) {
        checks.await("skeletons: it has turns again " + from, LIMIT, () -> {
            check(this.shotsOf(this.interrupted).isEmpty(), "an interrupted draw brought an arrow");
            return this.trace.isAdopted(this.interrupted);
        });
        checks.then("skeletons: show it the prey again " + from, () -> {
            check(!this.interrupted.isUsingItem(), "it draws its bow without prey");
            this.prey.setPermanentlyInvulnerable(false);
        });
        checks.await("skeletons: it shoots by its turns again " + from, LIMIT, () ->
                !this.shotsOf(this.interrupted, true).isEmpty());
    }

    /** Vanilla's skeletons keep to the shade by day, and burn. */
    private void scheduleDaylight(TickedChecks checks) {
        checks.await("skeletons: the one that is left has turns", LIMIT, () -> this.trace.isAdopted(this.held));
        checks.then("skeletons: open the room by day", () -> {
            this.server.getCommands().performPrefixedCommand(this.server.createCommandSourceStack(), "weather clear");
            this.server.getCommands().performPrefixedCommand(this.server.createCommandSourceStack(), "time set 6000");
            this.fillRoom(Blocks.AIR);
        });
        checks.await("skeletons: vanilla has it, and it burns", LIMIT, () -> {
            check(!this.held.isOnFire() || !this.trace.isAdopted(this.held), "a burning skeleton has turns");
            return this.held.isOnFire();
        });
    }

    private void scheduleEnd(TickedChecks checks) {
        checks.then("skeletons: the prey leaves, and everything is put back", () -> {
            this.checkShots();
            this.hunted.close();
            this.held.discard();
            this.shots.forEach(shot -> shot.arrow.discard());
            // What the dead one dropped.
            this.level.getEntitiesOfClass(ItemEntity.class, AABB.encapsulatingFullBlocks(
                    ROOM_START.above(this.groundY), ROOM_END.above(this.groundY))).forEach(Entity::discard);
            this.simulation().mobs().setGate(TurnGate.OPEN);
            for (Observer observer : this.observers) {
                observer.player.setPermanentlyInvulnerable(observer.invulnerable);
                this.teleport(observer.player, observer.home);
            }
        });
        checks.await("skeletons: the prey is gone and the observers are back", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName("Targeted") == null
                        && this.observersAreAt(this.observers.stream().map(Observer::home).toList()));
        // They have got their teleport, and so everything that was sent before it.
        checks.then("skeletons: nobody heard of one that it didn't have", () -> {
            for (Skeleton skeleton : this.skeletons) {
                check(this.observers.stream().allMatch(observer -> observer.find(UnknownEntity.class, unknown ->
                        unknown.entity() == skeleton.getId()) == null), () -> "a client was told of " + skeleton);
            }
        });
    }

    /** The observers are no prey, so that the skeletons have only one. */
    private void begin() {
        check(this.level.getDifficulty() != Difficulty.PEACEFUL, "the fixture's world has no hostile mobs");

        List<Observer> watching = new ArrayList<>();
        for (TestClient client : this.independence.clients()) {
            int id = client.view().player();
            ServerPlayer player = this.server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            watching.add(new Observer(client, player, player.position(), player.isPermanentlyInvulnerable(),
                    client.view().mark()));
            player.setPermanentlyInvulnerable(true);
        }
        this.observers = List.copyOf(watching);
        check(this.observers.size() == OBSERVERS.size(), "the clients are not connected");

        for (int i = 0; i < OBSERVERS.size(); i++) {
            this.teleport(this.observers.get(i).player, this.onGround(OBSERVERS.get(i)));
        }
        this.hunted = TestClient.connect("Targeted", this.server.getPort(), this.server.registryAccess());
    }

    /** Waits for another arrow that a turn has asked for. */
    private void awaitShot(TickedChecks checks, String when) {
        checks.then("skeletons: count the arrows " + when, () -> this.shotsBefore = this.shots.size());
        checks.await("skeletons: the shooter shoots " + when, LIMIT, () ->
                !this.shotsOf(this.shooter, true).isEmpty());
    }

    private void noteArrow(Entity entity) {
        if (!(entity instanceof AbstractArrow arrow) || !(arrow.getOwner() instanceof Skeleton skeleton)
                || !this.skeletons.contains(skeleton)) {
            return;
        }
        boolean adopted = this.trace.isAdopted(skeleton);
        this.shots.add(new Shot(skeleton, arrow, this.level.getGameTime(), adopted,
                adopted ? this.trace.judgedShot(skeleton) : 0));
    }

    /** Returns whether one of the skeletons hit, which then hurts nobody, not even the other skeleton. */
    private boolean noteHit(LivingEntity victim, @Nullable Entity attacker) {
        if (!(attacker instanceof Skeleton skeleton) || !this.skeletons.contains(skeleton)) {
            return false;
        }
        if (victim == this.prey) {
            this.hits++;
        }
        return true;
    }

    /** The skeleton's arrows since the steps began to count. */
    private List<Shot> shotsOf(Skeleton skeleton) {
        return this.shots.subList(this.shotsBefore, this.shots.size()).stream()
                .filter(shot -> shot.skeleton == skeleton).toList();
    }

    /** The same, either for its turns or for vanilla. */
    private List<Shot> shotsOf(Skeleton skeleton, boolean adopted) {
        return this.shotsOf(skeleton).stream().filter(shot -> shot.adopted == adopted).toList();
    }

    /** No turn has brought two arrows, and none came without a draw, also where a skeleton changed hands between. */
    private void checkShots() {
        for (Skeleton skeleton : this.skeletons) {
            Shot last = null;
            for (Shot shot : this.shots) {
                if (shot.skeleton != skeleton) {
                    continue;
                }
                if (last != null && last.adopted && shot.adopted) {
                    check(shot.slot - last.slot >= DRAW_TICKS, () -> "one draw brought two arrows: " + shot);
                }
                check(last == null || shot.time > last.time, () -> "two arrows came in one tick: " + shot);
                last = shot;
            }
        }
    }

    /** The turn has not ended, and nothing of it is to be seen: neither its move nor an arrow. */
    private void checkHeld() {
        this.heldTurn.checkHeldAlone();
        Vec3 planned = Objects.requireNonNull(this.heldTurn.held(), "no turn is held").planned();
        check(this.held.position().distanceTo(planned) >= SAME_PLACE,
                "the level has the skeleton where its unpublished turn wants it");
        check(this.observers.stream().allMatch(observer -> findMove(observer, this.held, move ->
                        move.position().distanceTo(planned) < SAME_PLACE) == null),
                "a client saw the skeleton's move before it was published");
        check(this.shotsOf(this.held).isEmpty(), "a skeleton shot while its turn was held");
    }

    private boolean sawArrow(Observer observer, Shot shot) {
        return observer.find(EntitySpawned.class, spawned -> spawned.entity() == shot.arrow.getId()) != null;
    }

    /** Walls and a ceiling. The fixture's floor is there already. */
    private void fillRoom(Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(ROOM_START, ROOM_END)) {
            if (pos.getY() == ROOM_END.getY() || pos.getX() == ROOM_START.getX() || pos.getX() == ROOM_END.getX()
                    || pos.getZ() == ROOM_START.getZ() || pos.getZ() == ROOM_END.getZ()) {
                this.level.setBlockAndUpdate(pos.above(this.groundY), block.defaultBlockState());
            }
        }
    }

    /** Around the prey, which has room in the middle. */
    private void fillWall(Block block) {
        BlockPos middle = BlockPos.containing(this.onGround(PREY));
        for (BlockPos pos : BlockPos.betweenClosed(middle.offset(-1, 0, -1), middle.offset(1, WALL_HEIGHT - 1, 1))) {
            if (pos.getX() != middle.getX() || pos.getZ() != middle.getZ()) {
                this.level.setBlockAndUpdate(pos, block.defaultBlockState());
            }
        }
    }

    private void teleport(ServerPlayer player, Vec3 spot) {
        check(player.teleportTo(this.level, spot.x, spot.y, spot.z, Set.of(), 0, 0, false),
                "a player was not placed");
    }

    private boolean observersAreAt(List<Vec3> spots) {
        boolean there = true;
        for (int i = 0; i < spots.size(); i++) {
            there &= isAt(this.observers.get(i).client, this.observers.get(i).player, spots.get(i));
        }
        return there;
    }

    private static boolean isAt(TestClient client, ServerPlayer player, Vec3 spot) {
        ClientView view = client.view();
        view.checkConnected();
        return view.status() == ClientView.Status.READY && player.position().distanceTo(spot) < SAME_PLACE
                && view.placement().position().distanceTo(spot) < SAME_PLACE;
    }

    /** The skeleton's first such move, or null. */
    private static @Nullable EntityMoved findMove(Observer observer, Skeleton skeleton,
                                                  Predicate<EntityMoved> wanted) {
        return observer.find(EntityMoved.class, move ->
                move.entity() == skeleton.getId() && wanted.test(move));
    }
}
