package com.synsenetwork.vanadium.crowdbench;

import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What makes a running server stutter: one thing after another happens in the middle of the crowd
 * ({@code crowd.stutters}), and the bench reports the longest tick and what the clients felt after each.
 */
final class Stutters {
    static final int JOINING = 20;

    /** Long enough for the next autosave to find changed chunks again, and for a stutter to pass. */
    static final int TICKS = 80;

    /** What a cause asked for may take this long. */
    static final int LIMIT = 600;

    /** Zombies, more than a server this size can tick in time. */
    private static final int OVERLOAD = 4_000;

    /** Players who die or enter portals together. */
    private static final int GROUP = 20;

    /** Blocks from one journey's goal to the next one's, where nobody has been. */
    private static final int TERRAIN = 20_000;

    /** Blocks between travellers who arrive together. */
    private static final int APART = 1_000;

    /** What is further east than this in the End has gone through a gateway. */
    private static final int OUTER_ISLANDS = 500;

    /** For portals, which would not stay without a frame. */
    private static final int WITHOUT_UPDATES = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    private static final Method AUTO_SAVE = Reflection.method(MinecraftServer.class, "autoSave");

    private static final List<BlockPos> GATEWAYS = IntStream.range(0, 5)
            .mapToObj(i -> ServerLevel.END_SPAWN_POINT.offset(0, 5, 16 * (i - 2))).toList();

    /** No two of them lead to the same place. */
    private static final List<BlockPos> RETURN_PORTALS = IntStream.range(0, GROUP)
            .mapToObj(i -> new BlockPos(40 * (i % 5 - 2) + 20, 64, 40 * (i / 5 - 2) + 20)).toList();

    /**
     * Something that happens at the end of a tick.
     *
     * @param leaving how many players it takes out of the crowd
     * @param ready   whether it can happen yet
     * @param done    whether what it asked for has happened
     */
    record Cause(String name, int leaving, BooleanSupplier ready, Runnable action, BooleanSupplier done) {
        Cause(String name, int leaving, Runnable action, BooleanSupplier done) {
            this(name, leaving, () -> true, action, done);
        }

        /** One that asks for nothing. */
        Cause(String name, Runnable action) {
            this(name, 0, action, () -> true);
        }
    }

    private final Crowd crowd;
    private final ServerLevel level;
    private final MinecraftServer server;
    private final SplittableRandom random = new SplittableRandom(99);
    private final List<Mob> summoned = new ArrayList<>();

    /** How many there were before others joined. */
    private int players;
    private final List<ServerPlayer> travellers = new ArrayList<>();

    /** Each leads to other places, so that a cause given several times finds new terrain every time. */
    private int journeys;
    private final List<Pig> pigs = new ArrayList<>();

    Stutters(Crowd crowd) {
        this.crowd = crowd;
        this.level = crowd.level();
        this.server = this.level.getServer();
    }

    /** The causes that {@code crowd.stutters} names, none or all of them. */
    List<Cause> select(String names) {
        if (names.isEmpty()) {
            return List.of();
        }

        List<Cause> all = this.all();
        if (names.equals("all")) {
            return all;
        }

        List<Cause> selected = new ArrayList<>();
        for (String name : names.split(",", -1)) {
            selected.add(all.stream().filter(cause -> cause.name().equals(name)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("no stutter '" + name + "'; there are "
                            + all.stream().map(Cause::name).toList())));
        }
        return selected;
    }

    private List<Cause> all() {
        return List.of(
                new Cause("nothing", () -> {
                }),
                new Cause("autosave", 0, () -> Reflection.call(AUTO_SAVE, this.server),
                        () -> LiveServer.vanadium().spareTime().isEmpty()),
                new Cause("join_20", 0, this::join, () -> this.server.getPlayerCount() >= this.players + JOINING),
                new Cause("summon_500", () -> this.summon(500)),
                new Cause("kill_500", this::killSummoned),
                new Cause("tnt_40", this::explode),
                new Cause("fill_64000", () -> this.fill(Blocks.STONE)),
                new Cause("clear_64000", () -> this.fill(Blocks.AIR)),
                new Cause("locate",
                        () -> LiveServer.runCommand(this.server, "locate structure minecraft:stronghold")),
                new Cause("new_terrain_10", 10, () -> this.travel(10), this::haveTerrain),
                new Cause("new_terrain_20", 20, () -> this.travel(20), this::haveTerrain),
                new Cause("respawn_20", GROUP, this::die, () -> this.haveArrived(Level.OVERWORLD)),
                new Cause("nether_portal_20", GROUP, () -> this.enter(Blocks.NETHER_PORTAL),
                        () -> this.haveArrived(Level.NETHER)),
                // After nether_portal_20, whose players return.
                new Cause("nether_return_20", 0,
                        () -> RETURN_PORTALS.stream().allMatch(this.level(Level.NETHER)::isLoaded),
                        this::returnFromNether, () -> this.haveArrived(Level.OVERWORLD)),
                new Cause("end_portal_20", GROUP, () -> this.enter(Blocks.END_PORTAL),
                        () -> this.haveArrived(Level.END)),
                // After end_portal_20, whose players keep the End loaded.
                new Cause("gateway_5", 0,
                        () -> GATEWAYS.stream().allMatch(this.level(Level.END)::isPositionEntityTicking),
                        this::openGateways, this::havePigsPassed),
                // Last: they stay.
                new Cause("overload", () -> this.summon(OVERLOAD)));
    }

    /** The bots after those of the crowd. */
    private void join() {
        this.players = this.server.getPlayerCount();
        this.crowd.connectOthers();
    }

    private double coordinate() {
        return this.random.nextDouble(2 - this.crowd.radius(), this.crowd.radius() - 2);
    }

    private void summon(int count) {
        for (int i = 0; i < count; i++) {
            Zombie zombie = EntityTypes.ZOMBIE.create(this.level, EntitySpawnReason.COMMAND);
            check(zombie != null, "could not create a zombie");
            zombie.snapTo(this.coordinate(), Crowd.GROUND, this.coordinate(), 0, 0);
            this.level.addFreshEntity(zombie);
            this.summoned.add(zombie);
        }
    }

    private void killSummoned() {
        for (Mob mob : this.summoned) {
            mob.kill(this.level);
        }
    }

    private void explode() {
        for (int i = 0; i < 40; i++) {
            PrimedTnt tnt = new PrimedTnt(this.level, this.coordinate(), Crowd.GROUND, this.coordinate(), null);
            tnt.setFuse(1);
            this.level.addFreshEntity(tnt);
        }
    }

    /** 40 x 40 x 40 blocks above the crowd, as a world editor sets them. */
    private void fill(Block block) {
        BlockPos corner = new BlockPos(-20, Crowd.GROUND + 40, -20);
        for (BlockPos pos : BlockPos.betweenClosed(corner, corner.offset(39, 39, 39))) {
            this.level.setBlock(pos, block.defaultBlockState(), Block.UPDATE_ALL);
        }
    }

    /** The next travellers: players who are still in the crowd. */
    private void choose(int count) {
        this.travellers.clear();
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            if (this.travellers.size() < count && this.crowd.contains(player)) {
                this.travellers.add(player);
            }
        }
        check(this.travellers.size() == count, "only " + this.travellers.size() + " players are left in the crowd");
        for (ServerPlayer traveller : this.travellers) {
            this.crowd.leave(traveller);
        }
    }

    /** Players each go where nobody has been. */
    private void travel(int count) {
        this.choose(count);
        this.journeys++;
        int corner = TERRAIN * this.journeys;
        for (int i = 0; i < count; i++) {
            this.travellers.get(i).connection.teleport(corner + APART * i, Crowd.GROUND, corner, 0, 0);
        }
    }

    /** Whether the chunks around every traveller have loaded. */
    private boolean haveTerrain() {
        for (ServerPlayer traveller : this.travellers) {
            if (traveller.touchingUnloadedChunk()) {
                return false;
            }
        }
        return true;
    }

    /** Twenty players die, and each has their respawn place where nobody has been. */
    private void die() {
        this.choose(GROUP);
        for (int i = 0; i < GROUP; i++) {
            ServerPlayer player = this.travellers.get(i);
            BlockPos place = new BlockPos(-TERRAIN - APART * i, Crowd.GROUND, -TERRAIN);
            player.setRespawnPosition(new ServerPlayer.RespawnConfig(
                    LevelData.RespawnData.of(Level.OVERWORLD, place, 0, 0), true), false);
            player.kill(this.level);
        }
    }

    /** Twenty players each stand in a portal of their own above the crowd, to a dimension where nobody has been. */
    private void enter(Block portal) {
        this.choose(GROUP);
        for (int i = 0; i < GROUP; i++) {
            BlockPos pos = new BlockPos(2 * (i % 5), Crowd.GROUND + 20, 2 * (i / 5));
            this.level.setBlock(pos, portal.defaultBlockState(), WITHOUT_UPDATES);
            teleport(this.travellers.get(i), pos);
        }
    }

    private static void teleport(ServerPlayer player, BlockPos pos) {
        player.connection.teleport(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0, 0);
    }

    private ServerLevel level(ResourceKey<Level> dimension) {
        ServerLevel level = this.server.getLevel(dimension);
        check(level != null, () -> "no " + dimension);
        return level;
    }

    /**
     * Each through a portal of their own, to a part of the overworld where nobody has been and no portal is in reach.
     */
    private void returnFromNether() {
        ServerLevel nether = this.level(Level.NETHER);
        this.travellers.clear();
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            if (player.level() == nether) {
                this.travellers.add(player);
            }
        }
        check(this.travellers.size() == GROUP, this.travellers.size() + " players are in the Nether");
        for (int i = 0; i < GROUP; i++) {
            ServerPlayer player = this.travellers.get(i);
            BlockPos pos = RETURN_PORTALS.get(i);
            nether.setBlock(pos.above(), Blocks.AIR.defaultBlockState(), WITHOUT_UPDATES);
            nether.setBlock(pos, Blocks.NETHER_PORTAL.defaultBlockState(), WITHOUT_UPDATES);
            teleport(player, pos);
            // They have just come through a portal.
            player.setPortalCooldown(0);
        }
    }

    /** Whether the travellers are in this dimension, and so is what they see first. */
    private boolean haveArrived(ResourceKey<Level> dimension) {
        for (ServerPlayer traveller : this.travellers) {
            // Who respawned is another object by now.
            ServerPlayer player = this.server.getPlayerList().getPlayer(traveller.getUUID());
            if (player == null || !player.isAlive() || player.level().dimension() != dimension
                    || !player.connection.hasClientLoaded() || player.touchingUnloadedChunk()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Five gateways that nobody has used, each with a pig inside: the first use looks for the other end and builds it.
     */
    private void openGateways() {
        ServerLevel end = this.level(Level.END);
        for (BlockPos pos : GATEWAYS) {
            end.setBlockAndUpdate(pos, Blocks.END_GATEWAY.defaultBlockState());
            Pig pig = EntityTypes.PIG.create(end, EntitySpawnReason.COMMAND);
            check(pig != null, "could not create a pig");
            pig.setNoGravity(true);
            pig.setPos(Vec3.atBottomCenterOf(pos));
            end.addFreshEntity(pig);
            this.pigs.add(pig);
        }
    }

    private boolean havePigsPassed() {
        for (Pig pig : this.pigs) {
            if (pig.getX() <= OUTER_ISLANDS) {
                return false;
            }
        }
        return true;
    }
}
