package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.TestPlayer;
import com.synsenetwork.vanadium.tracking.EntityTracker;
import com.synsenetwork.vanadium.tracking.EntityTrackerAccess;
import com.synsenetwork.vanadium.tracking.Slice;
import com.synsenetwork.vanadium.tracking.Tracked;
import com.synsenetwork.vanadium.tracking.TrackedAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;
import net.minecraft.world.scores.TeamColor;
import net.minecraft.world.waypoints.TrackedWaypoint;
import net.minecraft.world.waypoints.Waypoint;
import net.minecraft.world.waypoints.WaypointTransmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Clients in a crowd whose members move, mount, come and go, while the clients themselves teleport, ride, respawn,
 * spectate, leave and join. After every tick each client must have exactly the entities it should see, and its locator
 * bar must show what vanilla's would; once everything stands still, it must have the entities where the server does.
 * The clients see more mobs than they hear of at the full rate. A mod's listeners send them something about every
 * entity that comes or goes ({@link TrackingPayload}).
 */
final class TrackingChecks {
    /** What the names of the clients begin with. */
    static final String VIEWER = "Viewer";

    private static final int MOBS = 300;

    /** Of the mobs, a client among them sees more than this. */
    private static final int MOBS_IN_VIEW = MOBS / 8;
    private static final int HOPPERS = 30;
    private static final int BEACONS = 12;
    private static final int VIEWERS = 3;
    private static final String TEAM = "tracking_checks";
    private static final String ALOOF = "tracking_aloof";
    private static final int ROUNDS = 60;

    /** A jump's twelve ticks, and until the mob has stopped sliding. */
    private static final int LANDING_TICKS = 25;

    /** Chunks around the centre: more than a client sees, so that the crowd also moves in and out of view. */
    private static final int AREA = 4;
    private static final int HEIGHT = 100;

    /** Every how many ticks the clients hear of a pig that moves. */
    private static final int PIG_INTERVAL = 3;
    private static final int SETTLE_TICKS = 4 * PIG_INTERVAL;
    private static final int WALK_TICKS = 60;

    /** In blocks: shorter than the view distance. */
    private static final int NARROW_RANGE = 16;

    /** A client, and what it knows. */
    private record Viewer(TestPlayer client, ClientWorld world) {
        ServerPlayer player() {
            return this.client.player();
        }
    }

    /** A mob in the client's view, and how often the client had heard of it when it began to walk. */
    private record Walker(Pig mob, ClientWorld.Seen seen, int moves, int ticks) {
    }

    /** Somebody who looks into the given direction. */
    private record Facing(float yaw) implements TrackedWaypoint.Camera {
        @Override
        public Vec3 position() {
            return Vec3.ZERO;
        }
    }

    private final ServerLevel level;
    private final Scoreboard scoreboard;
    private final EntityTracker tracker;
    private final SplittableRandom random = new SplittableRandom(26);

    /** The world spawn's chunk: a player that dies here respawns here, under the same entity ID. */
    private final ChunkPos centre;
    private final List<Pig> mobs = new ArrayList<>();

    /** Of {@link #mobs}, those that fall, on a platform. The others hang in the air. */
    private final List<Pig> hoppers = new ArrayList<>();

    /** Mobs that took a ride of one tick to a place nearby. */
    private final List<Pig> hitchhikers = new ArrayList<>();

    /** Transmitters that no level has, so that they can be anywhere without a loaded chunk. */
    private final List<Pig> beacons = new ArrayList<>();
    private final List<Viewer> viewers = new ArrayList<>();
    private int round;

    /** Ticks since the churn ended. */
    private int still;

    private final List<Walker> walkers = new ArrayList<>();
    private int walkedTicks;

    /** Ticks since the walkers stopped. */
    private int waited;

    /** A new mob that is heard. */
    private Pig loud;

    /** A new mob that is gone in the same tick. */
    private Pig brief;

    /** A new mob that the first client's player watches through. */
    private Pig watched;

    /** A new mob that the second client's player mounts. */
    private Pig mount;

    /** An entity that is seen from {@link #NARROW_RANGE} only, and that no level has. */
    private Pig narrow;
    private Tracked narrowTracked;

    TrackingChecks(ServerLevel level) {
        this.level = level;
        this.scoreboard = level.getServer().getScoreboard();
        this.tracker = ((EntityTrackerAccess) level.getChunkSource().chunkMap).vanadium$tracker();
        this.centre = ChunkPos.containing(level.getRespawnData().pos());
    }

    void schedule(TickedChecks checks) {
        this.scheduleCrowd(checks);
        this.scheduleRates(checks);
        this.scheduleNewcomers(checks);
        this.scheduleRange(checks);

        checks.then("tracking: clean up", () -> {
            System.out.println("TRACKING_CHECKS_PASSED mobs=" + MOBS + " rounds=" + ROUNDS + " updates="
                    + this.viewers.stream().mapToLong(viewer -> viewer.world.updates()).sum());
            for (Viewer viewer : this.viewers) {
                viewer.client.close();
            }
            for (Pig mob : this.mobs) {
                mob.discard();
            }
            this.fillPlatform(Blocks.AIR);
            this.scoreboard.removePlayerTeam(this.team(ALOOF));
            for (Pig beacon : this.beacons) {
                this.level.getWaypointManager().untrackWaypoint(beacon);
            }
            for (ChunkPos chunk : this.area()) {
                this.level.setChunkForced(chunk.x(), chunk.z(), false);
            }
        });
    }

    private void scheduleCrowd(TickedChecks checks) {
        checks.then("tracking: load the area", () -> {
            for (ChunkPos chunk : this.area()) {
                this.level.setChunkForced(chunk.x(), chunk.z(), true);
            }
        });

        checks.awaitAsync("tracking: the area to tick entities", 150, () -> this.area().stream().allMatch(chunk ->
                this.level.isPositionEntityTicking(chunk.getMiddleBlockPosition(HEIGHT))));

        checks.then("tracking: the crowd and its clients join", () -> {
            for (int i = 0; i < MOBS; i++) {
                this.mobs.add(this.join(this.somewhere(AREA)));
            }
            this.fillPlatform(Blocks.STONE);
            // They must come to rest, which mobs that push each other do not.
            this.scoreboard.addPlayerTeam(ALOOF).setCollisionRule(Team.CollisionRule.NEVER);
            for (int i = 0; i < HOPPERS; i++) {
                this.hoppers.add(this.joinHopper());
            }
            this.mobs.addAll(this.hoppers);
            for (int i = 0; i < BEACONS; i++) {
                this.beacons.add(this.beacon());
            }
            for (int i = 0; i < VIEWERS; i++) {
                this.addViewer();
            }
        });

        checks.awaitAsync("tracking: the clients have their chunks", 150, () -> {
            this.compareAll();
            return this.viewers.stream().allMatch(TrackingChecks::seesCrowd);
        });

        checks.until("tracking: " + ROUNDS + " ticks of churn", () -> {
            this.compareAll();
            if (this.round == ROUNDS) {
                return true;
            }

            this.churn();
            for (Pig beacon : this.beacons) {
                this.moveBeacon(beacon);
            }
            this.disturbViewers();
            this.round++;
            return false;
        });

        checks.until("tracking: everything stands still", () -> {
            this.compareAll();
            this.still++;
            return this.still == SETTLE_TICKS;
        });

        checks.awaitAsync("tracking: every chunk in view arrives", 100, () -> {
            this.compareAll();
            return this.viewers.stream().allMatch(this::seesEverything);
        });

        checks.then("tracking: every client has the crowd where the server has it", () -> {
            for (Viewer viewer : this.viewers) {
                this.comparePositions(viewer);
            }
        });
    }

    /** A client hears of a walking mob at every update, and its updates cover the time between them. */
    private void scheduleRates(TickedChecks checks) {
        checks.then("tracking: a client in the middle of the crowd", () -> {
            // They would be the nearest, and do not walk.
            for (Pig hopper : this.hoppers) {
                hopper.discard();
            }
            this.mobs.removeAll(this.hoppers);
            Vec3 to = this.middle();
            this.viewers.getFirst().player().teleportTo(to.x, to.y, to.z);
        });

        checks.awaitAsync("tracking: it sees the crowd", 100, () -> {
            this.compare(this.viewers.getFirst());
            return seesCrowd(this.viewers.getFirst());
        });

        checks.then("tracking: the crowd starts to walk", () -> {
            ClientWorld world = this.viewers.getFirst().world;
            for (Pig mob : this.mobs) {
                if (!mob.isPassenger() && !mob.isVehicle() && world.ids().contains(mob.getId())) {
                    ClientWorld.Seen seen = world.get(mob.getId());
                    this.walkers.add(new Walker(mob, seen, seen.moves(), seen.ticks()));
                }
            }
            check(this.walkers.size() > MOBS_IN_VIEW, "only " + this.walkers.size() + " mobs in view");
        });

        checks.until("tracking: the crowd walks", () -> {
            for (Walker walker : this.walkers) {
                walker.mob.setPos(walker.mob.position().add(0.05, 0, 0));
                walker.mob.yHeadRot += 10;
            }
            this.walkedTicks++;
            return this.walkedTicks == WALK_TICKS;
        });

        checks.until("tracking: the crowd stops", () -> {
            this.compare(this.viewers.getFirst());
            this.waited++;
            return this.waited == SETTLE_TICKS;
        });

        checks.then("tracking: how often the client heard of the walkers, and where it has them", () -> {
            this.compareRates(this.viewers.getFirst().world);
            this.comparePositions(this.viewers.getFirst());
        });
    }

    private void compareRates(ClientWorld world) {
        for (Walker walker : this.walkers) {
            Pig mob = walker.mob;
            // Whoever walked out of view and maybe back is new to the client.
            if (!world.ids().contains(mob.getId()) || world.get(mob.getId()) != walker.seen) {
                continue;
            }

            int moves = walker.seen.moves() - walker.moves;
            int ticks = walker.seen.ticks() - walker.ticks;
            // Besides, a mob is told of once in 60 ticks, whether it moves or not.
            check(Math.abs(moves - WALK_TICKS / PIG_INTERVAL) <= 3,
                    mob + ": " + moves + " updates in " + WALK_TICKS + " ticks");
            check(Math.abs(ticks - WALK_TICKS) <= 2 * PIG_INTERVAL,
                    mob + ": its updates cover " + ticks + " of " + WALK_TICKS + " ticks");
        }
    }

    /** What happens to a mob in the very tick it is added, when no client has it, must not be lost. */
    private void scheduleNewcomers(TickedChecks checks) {
        checks.then("tracking: a new mob is heard, and another is gone in the same tick", () -> {
            Viewer viewer = this.viewers.getFirst();
            viewer.world.read();
            viewer.world.sounds().clear();
            viewer.world.soundingEntities().clear();
            this.loud = this.joinBeside(viewer);
            this.sound(this.loud);
            // Honey particles, which no mob here shows by itself.
            this.level.broadcastEntityEvent(this.loud, EntityEvent.HONEY_SLIDE);
            this.brief = this.joinBeside(viewer);
            this.level.broadcastEntityEvent(this.brief, EntityEvent.HONEY_SLIDE);
            this.brief.discard();
        });

        checks.then("tracking: the client heard of both", () -> {
            ClientWorld world = this.viewers.getFirst().world;
            world.read();
            for (Pig mob : List.of(this.loud, this.brief)) {
                check(world.ids().contains(mob.getId())
                        && world.get(mob.getId()).events().equals(List.of(EntityEvent.HONEY_SLIDE)),
                        "the client missed what " + mob + " did in its first tick");
            }
            Vec3 from = this.loud.position();
            check(world.sounds().stream().anyMatch(at -> at.distanceTo(from) < 0.5),
                    "nothing sounded at " + from + ", but at " + world.sounds());
            this.sound(this.loud);
        });

        checks.then("tracking: one has left, the other's sounds follow it", () -> {
            ClientWorld world = this.viewers.getFirst().world;
            world.read();
            check(!world.ids().contains(this.brief.getId()), "an entity that is gone stayed");
            check(world.soundingEntities().equals(List.of(this.loud.getId())),
                    "sounds came from " + world.soundingEntities() + ", not from " + this.loud);
        });

        checks.then("tracking: a player watches through a new mob, and another one mounts one", () -> {
            Viewer watching = this.viewers.getFirst();
            watching.player().setGameMode(GameType.SPECTATOR);
            watching.player().setCamera(this.loud);
            this.watched = this.joinBeside(watching);
            watching.player().setCamera(this.watched);
            Viewer riding = this.viewers.get(1);
            this.mount = this.joinBeside(riding);
            this.mount.addEffect(new MobEffectInstance(MobEffects.SPEED, 1000));
            check(riding.player().startRiding(this.mount, true, false), "the player did not mount");
        });

        checks.then("tracking: their clients know whom", () -> {
            for (Viewer viewer : this.viewers) {
                viewer.world.read();
            }
            Viewer watching = this.viewers.getFirst();
            Viewer riding = this.viewers.get(1);
            check(watching.world.camera() == this.watched.getId(),
                    "the client watches through " + watching.world.camera() + ", not " + this.watched);
            check(riding.world.get(this.mount.getId()).effects().equals(Set.of(MobEffects.SPEED)),
                    "the client does not know its mount's effects");
            watching.player().setCamera(null);
            watching.player().setGameMode(GameType.CREATIVE);
            riding.player().stopRiding();
            this.mobs.add(this.watched);
            this.mobs.add(this.mount);
        });

        checks.then("tracking: every client still has what it should", this::compareAll);
    }

    private Pig joinBeside(Viewer viewer) {
        return this.join(viewer.player().position().add(2, 0, 2));
    }

    private void sound(Pig mob) {
        this.level.playSound(null, mob, SoundEvents.TRIDENT_THROW, SoundSource.NEUTRAL, 1, 1);
    }

    /**
     * An entity type whose range is shorter than the view distance: none of vanilla's is, at this fixture's distance.
     */
    private void scheduleRange(TickedChecks checks) {
        checks.then("tracking: an entity with a range of 16 blocks, 15 blocks away", () -> {
            this.narrow = new Pig(EntityTypes.PIG, this.level);
            this.placeNarrow(NARROW_RANGE - 1);
            ChunkMap map = this.level.getChunkSource().chunkMap;
            ChunkMap.TrackedEntity tracked =
                    map.new TrackedEntity(this.narrow, NARROW_RANGE, UpdateInterval.periodic(PIG_INTERVAL), true);
            this.narrowTracked = ((TrackedAccess) tracked).vanadium$tracked();
            this.tracker.add(this.narrowTracked);
        });

        checks.then("tracking: it is in range, and moves a little out of it", () -> {
            check(this.seesNarrow(), "an entity in range was not spawned");
            this.placeNarrow(NARROW_RANGE + Slice.MARGIN - 2);
        });

        checks.then("tracking: it stays, and moves on", () -> {
            check(this.seesNarrow(), "an entity just out of range did not stay");
            this.placeNarrow(NARROW_RANGE + Slice.MARGIN + 2);
        });

        checks.then("tracking: it is gone, and comes nearer", () -> {
            check(!this.seesNarrow(), "an entity out of range stayed");
            this.placeNarrow(-NARROW_RANGE - Slice.MARGIN + 2);
        });

        checks.then("tracking: it is still gone, and comes back", () -> {
            check(!this.seesNarrow(), "an entity out of range was spawned");
            this.placeNarrow(-NARROW_RANGE + 1);
        });

        checks.then("tracking: it is in range again", () -> {
            check(this.seesNarrow(), "an entity that came back was not spawned");
            this.tracker.remove(this.narrowTracked);
        });

        checks.then("tracking: its tracker is removed", () ->
                check(!this.seesNarrow(), "a removed entity stayed"));
    }

    /** @param blocks how far from the first client's player, to the east */
    private void placeNarrow(int blocks) {
        this.narrow.setPos(this.viewers.getFirst().player().position().add(blocks, 0, 0));
    }

    private boolean seesNarrow() {
        ClientWorld world = this.viewers.getFirst().world;
        world.read();
        return world.ids().contains(this.narrow.getId());
    }

    private List<ChunkPos> area() {
        return ChunkPos.rangeClosed(this.centre, AREA).toList();
    }

    private Vec3 middle() {
        return Vec3.atLowerCornerOf(this.centre.getMiddleBlockPosition(HEIGHT));
    }

    /** @param chunks how far from the centre's middle, at most */
    private Vec3 somewhere(int chunks) {
        double reach = chunks * 16;
        return this.middle().add(this.random.nextDouble(-reach, reach), 0, this.random.nextDouble(-reach, reach));
    }

    /** The {@link #hoppers}' ground covers the whole centre. */
    private void fillPlatform(Block block) {
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                this.level.setBlockAndUpdate(this.platform(x, z), block.defaultBlockState());
            }
        }
    }

    private BlockPos platform(int x, int z) {
        return this.centre.getBlockAt(x, HEIGHT - 1, z);
    }

    private PlayerTeam team(String name) {
        return Objects.requireNonNull(this.scoreboard.getPlayerTeam(name), () -> "there is no team " + name);
    }

    private Pig join(Vec3 position) {
        Pig mob = new Pig(EntityTypes.PIG, this.level);
        mob.setPos(position);
        mob.setNoAi(true);
        mob.setNoGravity(true);
        mob.setPersistenceRequired();
        if (this.random.nextInt(10) == 0) {
            transmit(mob, this.random.nextDouble(20, 60));
        }
        check(this.level.addFreshEntity(mob), "could not add " + mob);
        return mob;
    }

    private Pig joinHopper() {
        Pig mob = new Pig(EntityTypes.PIG, this.level);
        BlockPos ground = this.platform(this.random.nextInt(1, 15), this.random.nextInt(1, 15));
        mob.setPos(Vec3.atBottomCenterOf(ground.above()));
        mob.removeAllGoals(_ -> true);
        mob.setPersistenceRequired();
        this.scoreboard.addPlayerToTeam(mob.getScoreboardName(), this.team(ALOOF));
        check(this.level.addFreshEntity(mob), "could not add " + mob);
        return mob;
    }

    private Pig beacon() {
        Pig mob = new Pig(EntityTypes.PIG, this.level);
        transmit(mob, this.random.nextDouble(100, 1000));
        // As after its first tick.
        mob.firstTick = false;
        this.moveBeacon(mob);
        this.level.getWaypointManager().trackWaypoint(mob);
        return mob;
    }

    /** @param range in blocks */
    private static void transmit(Pig mob, double range) {
        Objects.requireNonNull(mob.getAttribute(Attributes.WAYPOINT_TRANSMIT_RANGE)).setBaseValue(range);
    }

    /** Most take a step; the others go in sight, out of sight, or so far away that only their direction shows. */
    private void moveBeacon(Pig mob) {
        switch (this.random.nextInt(8)) {
            case 0 -> mob.setPos(this.somewhere(AREA));
            case 1 -> mob.setPos(this.somewhere(1).add(200, 0, 0));
            case 2 -> mob.setPos(this.somewhere(1).add(0, 0, -500));
            default -> mob.setPos(mob.position().add(this.random.nextDouble(-0.7, 0.7),
                    this.random.nextDouble(-0.2, 0.2), this.random.nextDouble(-0.7, 0.7)));
        }
    }

    private void addViewer() {
        String name = VIEWER + this.viewers.size();
        TestPlayer client = TestPlayer.joinRecording(this.level, name, this.somewhere(1));
        client.player().setGameMode(GameType.CREATIVE);
        this.viewers.add(new Viewer(client, new ClientWorld(name, client)));
    }

    private void churn() {
        this.hop();
        this.hitchhike();
        for (Pig mob : this.mobs) {
            if (this.hoppers.contains(mob) || this.hitchhikers.contains(mob)) {
                continue;
            }

            switch (this.random.nextInt(10)) {
                case 0 -> mob.setPos(this.somewhere(AREA));
                case 1, 2, 3, 4 -> mob.setPos(mob.position().add(this.random.nextDouble(-0.5, 0.5), 0,
                        this.random.nextDouble(-0.5, 0.5)));
                case 5 -> mob.yHeadRot = (float) this.random.nextDouble(360);
                case 6 -> mob.stopRiding();
                case 7 -> mob.setYRot((float) this.random.nextDouble(360));
            }
        }
        for (int i = 0; i < 4; i++) {
            Pig rider = this.anyMob();
            Pig vehicle = this.anyMob();
            if (rider != vehicle && !this.hoppers.contains(rider) && !this.hoppers.contains(vehicle)) {
                rider.startRiding(vehicle, true, false);
            }
        }
        // Their slots go to others within a few ticks.
        for (int i = 0; i < 6; i++) {
            Pig leaving = this.anyMob();
            if (this.hoppers.contains(leaving)) {
                continue;
            }

            this.mobs.remove(leaving);
            leaving.discard();
            this.mobs.add(this.join(this.somewhere(AREA)));
        }
        // Gone before any client can have heard of it.
        this.join(this.somewhere(1)).discard();
    }

    private Pig anyMob() {
        return this.mobs.get(this.random.nextInt(this.mobs.size()));
    }

    /** They walk a little, jump, and never leave the platform. The last ones have landed when the churn ends. */
    private void hop() {
        if (this.round > ROUNDS - LANDING_TICKS) {
            return;
        }

        for (Pig mob : this.hoppers) {
            if (!mob.onGround() || this.random.nextInt(4) != 0) {
                continue;
            }

            Vec3 inward = this.middle().subtract(mob.position()).scale(0.02);
            mob.setDeltaMovement(inward.add(this.random.nextDouble(-0.1, 0.1), this.random.nextBoolean() ? 0.42 : 0,
                    this.random.nextDouble(-0.1, 0.1)));
            mob.needsSync = true;
        }
    }

    /** Rides that no update of the mob falls into, between places so near that nobody is told the absolute one. */
    private void hitchhike() {
        for (Pig mob : this.hitchhikers) {
            mob.stopRiding();
        }
        this.hitchhikers.clear();
        for (int i = 0; i < 6; i++) {
            Pig rider = this.anyMob();
            Pig vehicle = this.anyMob();
            if (rider == vehicle || !this.isAlone(rider) || !this.isAlone(vehicle)) {
                continue;
            }

            rider.setPos(rider.position().add(0.3, 0, 0));
            vehicle.setPos(rider.position().add(1, 0, 0));
            if (rider.startRiding(vehicle, true, false)) {
                this.hitchhikers.add(rider);
            }
        }
    }

    /** Whether the mob is free to take part in a ride. */
    private boolean isAlone(Pig mob) {
        return !this.hoppers.contains(mob) && !mob.isPassenger() && !mob.isVehicle();
    }

    private void disturbViewers() {
        TestPlayer first = this.viewers.getFirst().client;
        ServerPlayer second = this.viewers.get(1).player();
        Viewer third = this.viewers.get(2);
        if (this.round % 5 == 0) {
            Vec3 to = this.somewhere(1);
            second.teleportTo(to.x, to.y, to.z);
        }

        switch (this.round) {
            case 5 -> {
                PlayerTeam team = this.scoreboard.addPlayerTeam(TEAM);
                team.setColor(Optional.of(TeamColor.DARK_AQUA));
                this.scoreboard.addPlayerToTeam(third.player().getScoreboardName(), team);
            }
            case 8 -> this.team(TEAM).setColor(Optional.of(TeamColor.BLACK));
            case 10 -> first.player().kill(this.level);
            case 11 -> first.send(new ServerboundClientCommandPacket(
                    ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
            case 12 -> this.scoreboard.removePlayerTeam(this.team(TEAM));
            case 13 -> {
                Pig vehicle = this.mobs.stream()
                        .filter(mob -> mob.isTransmittingWaypoint() && !this.hoppers.contains(mob))
                        .findFirst().orElseThrow();
                check(third.player().startRiding(vehicle, true, false), "the viewer did not mount");
            }
            case 15 -> second.setGameMode(GameType.SPECTATOR);
            case 20 -> this.level.getGameRules().set(GameRules.LOCATOR_BAR, false, this.level.getServer());
            case 23 -> this.level.getGameRules().set(GameRules.LOCATOR_BAR, true, this.level.getServer());
            case 25 -> second.setGameMode(GameType.CREATIVE);
            case 30 -> {
                ClientInformation defaults = ClientInformation.createDefault();
                first.send(new ServerboundClientInformationPacket(new ClientInformation(defaults.language(), 4,
                        defaults.chatVisibility(), defaults.chatColors(), defaults.modelCustomisation(),
                        defaults.mainHand(), defaults.textFilteringEnabled(), defaults.allowsListing(),
                        defaults.particleStatus())));
            }
            case 35 -> {
                third.client.close();
                this.viewers.remove(third);
                this.addViewer();
            }
        }
    }

    /** Whether the viewer's client has its chunks, and with them what is around it. */
    private static boolean seesCrowd(Viewer viewer) {
        return viewer.player().connection.hasClientLoaded() && viewer.world.ids().size() > MOBS_IN_VIEW;
    }

    private boolean seesEverything(Viewer viewer) {
        for (Entity entity : this.level.getAllEntities()) {
            if (shouldSee(viewer.player(), entity, 0) && !viewer.world.ids().contains(entity.getId())) {
                return false;
            }
        }
        return true;
    }

    /** Whether the entity is in the player's view and range, or at most {@code margin} blocks out of range. */
    private static boolean shouldSee(ServerPlayer player, Entity entity, int margin) {
        ChunkTrackingView.Positioned view = (ChunkTrackingView.Positioned) player.getChunkTrackingView();
        int dx = entity.getBlockX() - player.getBlockX();
        int dz = entity.getBlockZ() - player.getBlockZ();
        int reach = Math.min(entity.getType().clientTrackingRange(), view.viewDistance()) * 16 + margin;
        return entity != player && dx * dx + dz * dz <= reach * reach && view.contains(entity.chunkPosition())
                && entity.broadcastToPlayer(player);
    }

    private void compareAll() {
        for (Viewer viewer : this.viewers) {
            this.compare(viewer);
        }
    }

    private void compare(Viewer viewer) {
        ClientWorld world = viewer.world;
        world.read();
        ServerPlayer player = viewer.player();
        String who = "round " + this.round + ": " + player.getScoreboardName();
        int known = 0;
        for (Entity entity : this.level.getAllEntities()) {
            if (world.ids().contains(entity.getId())) {
                known++;
                check(shouldSee(player, entity, Slice.MARGIN), () -> who + " still has " + entity);
                ClientWorld.Seen seen = world.get(entity.getId());
                check(seen.announced() && !seen.dismissed(), () ->
                        "round " + this.round + ": no mod heard that " + player.getScoreboardName() + " has " + entity);
            } else if (shouldSee(player, entity, 0)) {
                // Its client does not have the chunk yet.
                check(player.connection.chunkSender.isPending(entity.chunkPosition().pack()),
                        () -> who + " lacks " + entity);
            }
        }
        check(known == world.ids().size(), () -> who + " has entities that are gone: " + this.gone(world));
        this.compareWaypoints(viewer);
    }

    private List<String> gone(ClientWorld world) {
        List<String> gone = new ArrayList<>();
        for (int id : world.ids()) {
            if (this.level.getEntity(id) == null) {
                ClientWorld.Seen seen = world.get(id);
                gone.add(id + " (" + seen.type() + " at " + seen.position() + ")");
            }
        }
        return gone;
    }

    private void compareWaypoints(Viewer viewer) {
        ServerPlayer player = viewer.player();
        Map<UUID, TrackedWaypoint> waypoints = viewer.world.waypoints();
        boolean isShown = this.level.getGameRules().get(GameRules.LOCATOR_BAR);
        int known = 0;
        for (WaypointTransmitter transmitter : this.level.getWaypointManager().transmitters()) {
            LivingEntity entity = (LivingEntity) transmitter;
            TrackedWaypoint shown = waypoints.get(entity.getUUID());
            // Vanilla's own decision, on how things are at the end of this tick.
            Optional<WaypointTransmitter.Connection> connection =
                    isShown ? entity.makeWaypointConnectionWith(player) : Optional.empty();
            String whose = "round " + this.round + ": on the locator bar of " + player.getScoreboardName() + ", "
                    + entity;
            if (connection.isEmpty()) {
                check(shown == null, () -> whose + " should not be");
                continue;
            }

            check(shown != null, () -> whose + " is missing");
            known++;
            this.compareWaypoint(player, entity, connection.get(), shown, whose);
        }
        check(known == waypoints.size(), "round " + this.round + ": the locator bar of " + player.getScoreboardName()
                + " shows who is gone");
    }

    /** @param connection what vanilla has decided to show of the entity */
    private void compareWaypoint(ServerPlayer player, LivingEntity entity, WaypointTransmitter.Connection connection,
                                 TrackedWaypoint shown, String whose) {
        Waypoint.Icon icon = entity.waypointIcon().cloneAndAssignStyle(entity);
        check(shown.icon().style.equals(icon.style) && rgb(shown.icon()).equals(rgb(icon)),
                () -> whose + " has the wrong icon");

        Vec3 direction = player.position().subtract(entity.position()).rotateClockwise90();
        float angle = (float) Mth.atan2(direction.z, direction.x);
        TrackedWaypoint exact = switch (connection) {
            case WaypointTransmitter.EntityBlockConnection _ ->
                    TrackedWaypoint.setPosition(entity.getUUID(), icon, entity.blockPosition());
            case WaypointTransmitter.EntityChunkConnection _ ->
                    TrackedWaypoint.setChunk(entity.getUUID(), icon, entity.chunkPosition());
            default -> TrackedWaypoint.setAzimuth(entity.getUUID(), icon, angle);
        };
        check(shown.getClass() == exact.getClass(), () -> whose + " is a " + shown.getClass().getSimpleName()
                + ", not a " + exact.getClass().getSimpleName());

        double distanceSquared = shown.distanceSquared(entity);
        switch (connection) {
            // Half a block's diagonal, and the one block it may move unsaid.
            case WaypointTransmitter.EntityBlockConnection _ -> check(distanceSquared < 1.9 * 1.9,
                    () -> whose + " is " + Math.sqrt(distanceSquared) + " blocks off");
            case WaypointTransmitter.EntityChunkConnection _ -> check(distanceSquared == exact.distanceSquared(entity),
                    () -> whose + " is in another chunk");
            default -> {
                Facing towards = new Facing((float) Math.toDegrees(angle));
                double off = shown.yawAngleToCamera(this.level, towards, _ -> 0);
                check(Math.abs(off) < 0.51, () -> whose + " is " + off + " degrees off");
            }
        }
    }

    /** The client gets no alpha. */
    private static Optional<Integer> rgb(Waypoint.Icon icon) {
        return icon.color.map(color -> color & 0xFFFFFF);
    }

    private void comparePositions(Viewer viewer) {
        ClientWorld world = viewer.world;
        int compared = 0;
        for (Pig mob : this.mobs) {
            if (!world.ids().contains(mob.getId())) {
                continue;
            }

            ClientWorld.Seen seen = world.get(mob.getId());
            check(Mth.packDegrees(seen.yRot()) == Mth.packDegrees(mob.getYRot())
                    && Mth.packDegrees(seen.headRot()) == Mth.packDegrees(mob.yHeadRot),
                    mob + " faces " + mob.getYRot() + " and looks to " + mob.yHeadRot + ", on the client "
                            + seen.yRot() + " and " + seen.headRot());
            Entity vehicle = mob.getVehicle();
            // At the edge of a client's range it may know only one of the two.
            if (vehicle != null && !world.ids().contains(vehicle.getId())) {
                continue;
            }

            Integer ridden = vehicle == null ? null : vehicle.getId();
            check(Objects.equals(world.vehicle(mob.getId()), ridden),
                    mob + " rides " + ridden + ", on the client " + world.vehicle(mob.getId()));
            // A client moves passengers with their vehicle.
            if (vehicle != null) {
                continue;
            }

            double distance = seen.position().distanceTo(mob.trackingPosition());
            check(distance < 0.01, mob + " is " + distance + " blocks away from where the client has it");
            compared++;
            // Not told of what gravity gives a mob on the ground, but of the end of its fall.
            if (this.hoppers.contains(mob)) {
                check(seen.movement().lengthSqr() < 0.3 * 0.3,
                        mob + " stands, on the client it moves by " + seen.movement());
            }
        }
        check(compared > MOBS_IN_VIEW, "only " + compared + " mobs to compare");
    }
}
