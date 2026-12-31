package com.synsenetwork.vanadium.mixedbench;

import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ColumnPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A simulated client walking a fixed route, one move packet per tick. Builders circle their base at walking speed;
 * explorers sprint out and back along a straight line, so chunks keep unloading behind them and reloading from disk.
 * Each route is a stone road one block above the highest terrain, tree or water along it, so the client's level
 * straight-line moves pass vanilla movement validation without simulating jumps or falls, and nothing natural is cut. A
 * walker waits while the chunk ahead is not loaded.
 */
final class Walker {
    /** Explorers start so many blocks from the base centre, outside the builders' ring. */
    private static final int START = 30;

    /** How many blocks further they go. */
    private static final int ROUTE = 192;

    private final ServerLevel level;
    private final MixedBase base;
    private final boolean isExplorer;

    /** Keeps several builders, or several explorers, of one base apart. */
    private final int lane;

    /** Blocks per tick. */
    private final double speed;

    /** A builder's distance from the base centre. */
    private final int radius;

    /** Along the z axis: even bases explore north, odd bases south. */
    private final int direction;

    /** How far it has walked. */
    private double distance;

    /** The height of the road's surface, known once that is paved. */
    private double y;

    /** Connected by {@link #join}. */
    private TestPlayer client;
    private long stalls;

    /** @param round how many walkers the base has already; every other one is an explorer */
    Walker(ServerLevel level, MixedBase base, int round) {
        this.level = level;
        this.base = base;
        this.isExplorer = round % 2 == 1;
        this.lane = round / 2;
        this.speed = this.isExplorer ? 0.2806 : 0.2158;
        this.radius = 24 + 4 * this.lane;
        this.direction = base.index() % 2 == 0 ? -1 : 1;
    }

    /** Chunks the route crosses, packed, so setup can generate them before paving and measuring. */
    Set<Long> routeChunks() {
        Set<Long> chunks = new HashSet<>();
        for (ColumnPos column : this.columns()) {
            chunks.add(ChunkPos.pack(SectionPos.blockToSectionCoord(column.x()),
                    SectionPos.blockToSectionCoord(column.z())));
        }
        return chunks;
    }

    /** Block columns of the route: a band three blocks wide around the walking line. */
    private List<ColumnPos> columns() {
        BlockPos centre = this.base.centre();
        List<ColumnPos> columns = new ArrayList<>();
        if (this.isExplorer) {
            int lineX = centre.getX() + 6 * this.lane;
            for (int along = START - 2; along <= START + ROUTE + 2; along++) {
                for (int x = lineX - 1; x <= lineX + 1; x++) {
                    columns.add(new ColumnPos(x, centre.getZ() + this.direction * along));
                }
            }
            return columns;
        }

        int reach = this.radius + 2;
        for (int dx = -reach; dx <= reach; dx++) {
            for (int dz = -reach; dz <= reach; dz++) {
                if (Math.abs(Math.hypot(dx, dz) - this.radius) <= 1.5) {
                    columns.add(new ColumnPos(centre.getX() + dx, centre.getZ() + dz));
                }
            }
        }
        return columns;
    }

    /** Lays the road on the first free height above every motion-blocking block (leaves, fluids) along the route. */
    void pave() {
        List<ColumnPos> columns = this.columns();
        int floor = this.level.getSeaLevel();
        for (ColumnPos column : columns) {
            floor = Math.max(floor, this.base.surface(column.x(), column.z()));
        }
        for (ColumnPos column : columns) {
            this.level.setBlock(new BlockPos(column.x(), floor, column.z()), Blocks.STONE.defaultBlockState(),
                    MixedBase.QUIET);
        }
        this.y = floor + 1;
    }

    /**
     * Joins at the beginning of the route.
     *
     * @param number part of the player's name
     */
    void join(int number) {
        String name = "Mixed" + (this.isExplorer ? "Explorer" : "Builder") + number;
        this.client = TestPlayer.joinAnswering(this.level, name, this.position(0));
        ServerPlayer player = this.client.player();
        player.setGameMode(GameType.SURVIVAL);
        // Mobs target and hit the players, but no player dies, starves or leaves its route.
        addEffect(player, MobEffects.RESISTANCE, 4);
        addEffect(player, MobEffects.SATURATION, 0);
        addEffect(player, MobEffects.REGENERATION, 1);
    }

    private static void addEffect(ServerPlayer player, Holder<MobEffect> effect, int amplifier) {
        player.addEffect(
                new MobEffectInstance(effect, MobEffectInstance.INFINITE_DURATION, amplifier, false, false));
    }

    /** Where the route is after so many blocks. */
    private Vec3 position(double distance) {
        double x = this.base.centre().getX() + 0.5;
        double z = this.base.centre().getZ() + 0.5;
        if (this.isExplorer) {
            double along = distance % (2 * ROUTE);
            if (along > ROUTE) {
                along = 2 * ROUTE - along;
            }
            return new Vec3(x + 6 * this.lane, this.y, z + this.direction * (START + along));
        }

        // The ring clears the 32×32 platform's corners (21.9 blocks from the centre).
        double angle = distance / this.radius + this.lane * Math.PI / 3;
        return new Vec3(x + this.radius * Math.cos(angle), this.y, z + this.radius * Math.sin(angle));
    }

    /** Whether the client has loaded, and the chunk around it ticks entities. */
    boolean isReady() {
        ServerPlayer player = this.client.player();
        return player.connection.hasClientLoaded() && this.level.isPositionEntityTicking(player.blockPosition());
    }

    /** One client tick: sends the next step. */
    void step() {
        if (!this.client.player().connection.hasClientLoaded()) {
            return;
        }

        Vec3 next = this.position(this.distance + this.speed);
        int chunkX = SectionPos.blockToSectionCoord(next.x);
        int chunkZ = SectionPos.blockToSectionCoord(next.z);
        if (this.level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) {
            this.stalls++;
            return;
        }

        Vec3 from = this.position(this.distance);
        float yaw = (float) (Math.atan2(next.z - from.z, next.x - from.x) * 180 / Math.PI) - 90;
        this.distance += this.speed;
        this.client.send(new ServerboundMovePlayerPacket.PosRot(next, yaw, 0, true, false));
    }

    /** Ticks the walker stood still because the chunk ahead was not loaded yet. */
    long stalls() {
        return this.stalls;
    }

    /** Times the server placed the client: when it joined, then e.g. after a rejected move. */
    long corrections() {
        return this.client.placements();
    }

    void leave() {
        this.client.close();
    }
}
