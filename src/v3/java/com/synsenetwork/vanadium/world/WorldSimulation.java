package com.synsenetwork.vanadium.world;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.blast.BlastTurns;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.combat.CombatTurns;
import com.synsenetwork.vanadium.demand.PlayerDemand;
import com.synsenetwork.vanadium.drop.DropTurns;
import com.synsenetwork.vanadium.due.DueTurns;
import com.synsenetwork.vanadium.falling.FallTurns;
import com.synsenetwork.vanadium.fluid.FluidTurns;
import com.synsenetwork.vanadium.furnace.FurnaceTurns;
import com.synsenetwork.vanadium.light.LightTurns;
import com.synsenetwork.vanadium.machine.MachineTurns;
import com.synsenetwork.vanadium.menu.MenuTurns;
import com.synsenetwork.vanadium.merging.MergeTurns;
import com.synsenetwork.vanadium.mob.MobTurns;
import com.synsenetwork.vanadium.orb.OrbTurns;
import com.synsenetwork.vanadium.pickup.PickupTurns;
import com.synsenetwork.vanadium.poi.PoiProbes;
import com.synsenetwork.vanadium.projectile.ArrowTurns;
import com.synsenetwork.vanadium.randomtick.RandomTicks;
import com.synsenetwork.vanadium.redstone.RedstoneTurns;
import com.synsenetwork.vanadium.spawning.NaturalSpawns;
import com.synsenetwork.vanadium.spawning.SpawnCounts;
import com.synsenetwork.vanadium.streaming.StreamingTurns;
import com.synsenetwork.vanadium.travel.PortalTravel;
import com.synsenetwork.vanadium.vehicle.VehicleTurns;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/**
 * The parts of one level that Vanadium simulates and the terrain they share.
 * {@link WorldSimulations} starts and closes it. A level without one is vanilla's alone.
 *
 * <p>The live level belongs to the server thread, and so do all methods here.
 */
public final class WorldSimulation {
    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final MobTurns mobs;
    private final PickupTurns pickups;
    private final MachineTurns machines;
    private final DueTurns due;
    private final BlastTurns blasts;
    private final ArrowTurns arrows;
    private final PoiProbes probes;
    private final LightTurns light;
    private final PlayerDemand demand;
    private final StreamingTurns streaming;
    private final CombatTurns combat;
    private final SpawnCounts spawnCounts;
    private final NaturalSpawns naturalSpawns;
    private final PortalTravel travel;
    private final RedstoneTurns redstone;
    private final FluidTurns fluids;
    private final MergeTurns merges;
    private final MenuTurns menus;
    private final VehicleTurns vehicles;
    private final DropTurns drops;
    private final FurnaceTurns furnaces;
    private final RandomTicks randomTicks;
    private final OrbTurns orbs;
    private final FallTurns falls;

    /** Set before the mobs are settled for the last time. */
    private boolean closing;

    /** @param dimension the server's number for this level in the keys of its slots */
    WorldSimulation(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.columns = new ColumnDirectory(level, dimension, server.publications(), server.hostPublisher());
        this.mobs = new MobTurns(server, level, this.columns);
        this.pickups = new PickupTurns(server, level, dimension);
        this.machines = new MachineTurns(server, level, dimension);
        this.due = new DueTurns(server, level);
        this.blasts = new BlastTurns(server, level, this.columns);
        this.arrows = new ArrowTurns(server, this.columns);
        this.probes = new PoiProbes(server, level, this.columns);
        this.light = LightTurns.start(server.turns(), server.lightSolvers(), level);
        this.demand = PlayerDemand.start(server.turns(), level);
        this.streaming = new StreamingTurns(server, level);
        this.combat = new CombatTurns(server, level, dimension);
        this.spawnCounts = new SpawnCounts(server, level, dimension);
        this.naturalSpawns = new NaturalSpawns(server, level, this.columns);
        this.travel = new PortalTravel(server, level);
        this.redstone = new RedstoneTurns(server, level);
        this.fluids = new FluidTurns(server, level, this.columns);
        this.merges = new MergeTurns(server, level, dimension);
        this.menus = new MenuTurns(server, level, dimension);
        this.vehicles = new VehicleTurns(server, level, this.columns);
        this.drops = new DropTurns(server, level, this.columns, this.merges);
        this.furnaces = new FurnaceTurns(server, level, dimension);
        this.randomTicks = new RandomTicks(server, level);
        this.orbs = new OrbTurns(server, level, this.columns);
        this.falls = new FallTurns(server, level, this.columns);
    }

    /** The level's, or null before it starts and after it has closed. */
    public static @Nullable WorldSimulation of(ServerLevel level) {
        return ((WorldSimulationAccess) level).vanadium$simulation();
    }

    public ServerLevel level() {
        return this.level;
    }

    public ColumnDirectory columns() {
        return this.columns;
    }

    public MobTurns mobs() {
        return this.mobs;
    }

    public PickupTurns pickups() {
        return this.pickups;
    }

    public MachineTurns machines() {
        return this.machines;
    }

    public DueTurns due() {
        return this.due;
    }

    public BlastTurns blasts() {
        return this.blasts;
    }

    public ArrowTurns arrows() {
        return this.arrows;
    }

    public PoiProbes probes() {
        return this.probes;
    }

    public FallTurns falls() {
        return this.falls;
    }

    public OrbTurns orbs() {
        return this.orbs;
    }

    public RandomTicks randomTicks() {
        return this.randomTicks;
    }

    public FurnaceTurns furnaces() {
        return this.furnaces;
    }

    public DropTurns drops() {
        return this.drops;
    }

    public VehicleTurns vehicles() {
        return this.vehicles;
    }

    public MenuTurns menus() {
        return this.menus;
    }

    public MergeTurns merges() {
        return this.merges;
    }

    public FluidTurns fluids() {
        return this.fluids;
    }

    public RedstoneTurns redstone() {
        return this.redstone;
    }

    public PortalTravel travel() {
        return this.travel;
    }

    public NaturalSpawns naturalSpawns() {
        return this.naturalSpawns;
    }

    public SpawnCounts spawnCounts() {
        return this.spawnCounts;
    }

    public CombatTurns combat() {
        return this.combat;
    }

    public StreamingTurns streaming() {
        return this.streaming;
    }

    /**
     * In place of vanilla's tick of an entity and its passengers, which the level only asks for while the entity is
     * neither removed nor frozen and its chunk ticks entities. False if vanilla has to do it.
     */
    public boolean tick(Entity entity) {
        this.checkHost();
        return !this.closing && (this.mobs.tick(entity) || this.vehicles.tick(entity)
                || this.arrows.tick(entity) || this.drops.tick(entity) || this.orbs.tick(entity)
                || this.falls.tick(entity));
    }

    /** A rider no longer moves by itself. The boat carrying it keeps its own turns. Server thread. */
    public void stopIndependentMotion(Entity entity) {
        this.mobs.remove(entity);
        this.arrows.remove(entity);
        this.drops.remove(entity);
        this.orbs.remove(entity);
        this.falls.remove(entity);
    }

    /** While out of ticking range or waiting in a portal, the whole vehicle must stay where it is. */
    public void stopTicking(Entity entity) {
        this.stopIndependentMotion(entity);
        this.vehicles.remove(entity);
    }

    /**
     * When an entity leaves the level's loaded entities: it died, changed the dimension or its chunk goes. Its chunk's
     * entities aren't saved yet then.
     */
    public void entityUnloaded(Entity entity) {
        this.checkHost();
        // The last projection can move a mob out of the loaded chunks. Closing settles every mob by itself.
        if (!this.closing) {
            this.stopTicking(entity);
            this.pickups.remove(entity);
            this.merges.remove(entity);
            this.combat.remove(entity);
            this.menus.remove(entity);
        }
    }

    /** Settles the last pickups and poses before vanilla saves, and then lets go of the terrain. */
    void close() {
        this.checkHost();
        this.closing = true;
        try (this.light; this.due; this.columns; this.blasts; this.arrows; this.probes; this.mobs; this.machines;
                this.demand; this.streaming; this.combat; this.spawnCounts; this.naturalSpawns; this.travel;
                this.redstone; this.fluids; this.merges; this.menus; this.vehicles; this.drops; this.furnaces;
                this.randomTicks; this.orbs; this.falls) {
            this.pickups.close();
        }
    }

    private void checkHost() {
        if (!this.level.getServer().isSameThread()) {
            throw new IllegalStateException("only the server thread may touch a live level, not "
                    + Thread.currentThread().getName());
        }
    }
}
