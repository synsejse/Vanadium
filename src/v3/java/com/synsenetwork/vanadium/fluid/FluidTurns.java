package com.synsenetwork.vanadium.fluid;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * The water and lava of one level. A scheduled tick that is due only notes its flow here. A {@link FlowTurn} finds on
 * captured terrain where the flows of one section go, and {@link #pump} installs the result in the live world, through
 * the same methods of Minecraft's that do it in vanilla.
 *
 * <p>Flows that are close see each other's changes, so those of one section share a turn and run in order. A section
 * has one turn at a time and waits for no other section. A result only counts if every block that the flow looked at is
 * as the turn saw it, which is checked right before its changes and after those of the flow before it. Otherwise the
 * flow is solved again, and after {@value #MAX_REFUSALS} refusals Minecraft runs it at once. Flows of two sections can
 * meet at their border, where one of them is refused then.
 *
 * <p>No flow is lost. Until its changes are complete it is here, a save has it as a scheduled tick, and Minecraft gets
 * it back if its chunk goes or stops ticking, or when the level closes. To run one again changes nothing, because its
 * result only depends on the blocks. Only whoever clears the scheduled ticks of an area clears its flows, too.
 *
 * <p>One per level, which closes it. Server thread, except where it says otherwise.
 */
public final class FluidTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** The flows that one turn solves, and how many sections have one or its result at a time. Chosen, not measured. */
    static final int MAX_FLOWS = 64;
    static final int MAX_TURNS = 256;

    /** As many as vanilla runs in one tick. Minecraft runs those that come while so many wait. */
    private static final int MAX_WAITING = 1 << 16;

    /** After this much time a pump installs no other section's flows. Chosen, not measured. */
    private static final long PUMP_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    static final int MAX_REFUSALS = 4;

    /** In blocks. Further out a flow could get to where vanilla has no blocks any more. */
    private static final int MAX_COORDINATE = Level.MAX_LEVEL_SIZE - SectionPos.SECTION_SIZE;

    private record Sent(FlowTurn turn, TurnHandle handle) {
    }

    private final FlowHost host;
    private final FlowSolvers solvers;
    private final TurnPool turns;

    /** The lowest and the highest section of the level. */
    private final int minSectionY;
    private final int maxSectionY;

    /** The flows that need a turn, by packed section and then by packed block position, the oldest first. */
    private final Long2ObjectLinkedOpenHashMap<Long2ObjectLinkedOpenHashMap<Flow>> waiting =
            new Long2ObjectLinkedOpenHashMap<>();

    /** By packed section, the oldest first apart from those that a pump has found unsolved. */
    private final Long2ObjectLinkedOpenHashMap<Sent> sent = new Long2ObjectLinkedOpenHashMap<>();

    /** How many flows are in {@link #waiting}. */
    private int waitingCount;

    /** Set while Minecraft runs a flow that no turn can solve. */
    private boolean leftToMinecraft;
    private boolean warnedOfFullPool;
    private boolean warnedOfFullQueue;
    private boolean closed;

    private final LongAdder installedFromTurns = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private final LongAdder solvedByHost = new LongAdder();
    private final LongAdder handedBack = new LongAdder();

    /** Before the level ticks, once the registries are frozen and the tags are there. */
    public FluidTurns(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this(new LiveFluids(level), new FlowSolvers(server.publications(), server.turns().workerCount(),
                columns::view, level.getMinY(), level.getMaxY()), server.turns());
    }

    /** For tests, which have no level. */
    FluidTurns(FlowHost host, FlowSolvers solvers, TurnPool turns) {
        this.host = host;
        this.solvers = solvers;
        this.turns = turns;
        this.minSectionY = SectionPos.blockToSectionCoord(solvers.minY());
        this.maxSectionY = SectionPos.blockToSectionCoord(solvers.maxY());
        host.connect(this);
    }

    /** For tests, from any thread: all flows that are solved from now on pass this gate. */
    public void setGate(FlowGate gate) {
        this.solvers.setGate(gate);
    }

    /** Any thread. */
    public FluidProgress progress() {
        return new FluidProgress(this.solvers.solved(), this.installedFromTurns.sum(), this.refused.sum(),
                this.solvedByHost.sum(), this.handedBack.sum());
    }

    /** After the server has reloaded its tags. Results that were solved with the old ones don't count. */
    public void reloadMaterials() {
        if (!this.closed) {
            this.host.reloadMaterials();
        }
    }

    /**
     * In place of vanilla's tick of a fluid. False if vanilla has to do it, as for the fluids of mods.
     *
     * @param type of the fluid that is there
     */
    public boolean defer(BlockPos pos, Fluid type) {
        if (this.closed || this.leftToMinecraft
                || FluidMaterials.kindOf(type) == 0
                || SectionPos.blockToSectionCoord(pos.getY()) < this.minSectionY
                || SectionPos.blockToSectionCoord(pos.getY()) > this.maxSectionY
                || Math.abs(pos.getX()) > MAX_COORDINATE
                || Math.abs(pos.getZ()) > MAX_COORDINATE) {
            return false;
        }

        if (this.waitingCount >= MAX_WAITING) {
            if (!this.warnedOfFullQueue) {
                this.warnedOfFullQueue = true;
                LOGGER.warn("{} fluid updates are waiting. Minecraft runs further updates until there is room.",
                        MAX_WAITING);
            }
            return false;
        }

        long position = pos.asLong();
        if (this.waitingIn(SectionPos.asLong(pos)).put(position, new Flow(position, type, 0)) == null) {
            this.waitingCount++;
        }
        return true;
    }

    private Long2ObjectLinkedOpenHashMap<Flow> waitingIn(long section) {
        Long2ObjectLinkedOpenHashMap<Flow> flows = this.waiting.get(section);
        if (flows == null) {
            flows = new Long2ObjectLinkedOpenHashMap<>();
            this.waiting.put(section, flows);
        }
        return flows;
    }

    /** Whether every flow is done. */
    boolean isIdle() {
        return this.waiting.isEmpty() && this.sent.isEmpty();
    }

    /**
     * Installs what turns have solved, and gives turns to what waits. Several times in each tick of the level, but not
     * while the game is frozen: then no fluid flows in vanilla either.
     */
    public void pump() {
        if (this.closed || this.isIdle()) {
            return;
        }

        FlowRules rules = this.host.rules();
        try {
            this.installSolved(rules);
        } finally {
            this.host.forgetChunks();
        }
        if (rules.areSupported()) {
            this.sendWaiting(rules);
        } else {
            this.runWaiting();
        }
    }

    private void installSolved(FlowRules rules) {
        long start = System.nanoTime();
        for (int left = this.sent.size(); left > 0; left--) {
            long section = this.sent.firstLongKey();
            Sent next = this.sent.removeFirst();
            SolvedFlows solved = next.turn.solved();
            if (solved == null) {
                this.sent.put(section, next);
                continue;
            }

            this.install(next.turn, solved, rules);
            if (System.nanoTime() - start >= PUMP_NANOS) {
                return;
            }
        }
    }

    /** Whatever it doesn't get to, also if a block throws, waits for another turn before all others of the section. */
    private void install(FlowTurn turn, SolvedFlows solved, FlowRules rules) {
        Flow[] flows = turn.flows();
        List<Flow> refusedFlows = new ArrayList<>();
        int next = 0;
        try {
            boolean sameRules = turn.rules().equals(rules);
            while (next < solved.count()) {
                Flow flow = flows[next];
                if (!this.host.isTicking(ChunkPos.pack(BlockPos.of(flow.position())))) {
                    this.handBack(flow);
                } else if (sameRules && this.installFlow(flow, solved, next)) {
                    this.installedFromTurns.increment();
                } else {
                    this.refused.increment();
                    if (flow.refusals() + 1 >= MAX_REFUSALS) {
                        this.runOnHost(flow);
                    } else {
                        refusedFlows.add(new Flow(flow.position(), flow.type(), flow.refusals() + 1));
                    }
                }
                next++;
            }
            if (solved.nextIsMinecrafts()) {
                this.runOnHost(flows[next]);
                next++;
            }
        } finally {
            for (int i = flows.length - 1; i >= next; i--) {
                this.putFirst(turn.section(), flows[i]);
            }
            for (Flow flow : refusedFlows.reversed()) {
                this.putFirst(turn.section(), flow);
            }
        }
    }

    /**
     * False if something has changed that the flow depends on. What it has done until then is right, because its first
     * change was current. The others then come from another turn, or from the tick that the first one has scheduled.
     */
    private boolean installFlow(Flow flow, SolvedFlows solved, int index) {
        if (!solved.isCurrent(index, this.host)) {
            return false;
        }

        for (int edit = solved.firstEdit(index); edit < solved.editEnds()[index]; edit++) {
            BlockPos pos = BlockPos.of(solved.editPositions()[edit]);
            BlockState before = Block.stateById(solved.editStates()[edit]);
            // The blocks around the change before this one have heard of it.
            if (this.host.state(pos) != before) {
                return false;
            }

            FluidState fluid = FluidMaterials.stateOf(solved.edits()[edit] & FluidMaterials.FLUID);
            int direction = solved.edits()[edit] >> SolvedFlows.DIRECTION_SHIFT;
            if (direction == SolvedFlows.OWN) {
                this.host.change(pos, before, fluid);
            } else {
                this.host.spread(pos, before, Direction.values()[direction], fluid);
            }
        }
        return true;
    }

    /** A flow that was noted at the same block since stays, as what is there now is what it was noted for. */
    private void putFirst(long section, Flow flow) {
        Long2ObjectLinkedOpenHashMap<Flow> flows = this.waitingIn(section);
        if (!flows.containsKey(flow.position())) {
            flows.putAndMoveToFirst(flow.position(), flow);
            this.waitingCount++;
        }
    }

    /** Minecraft waits for chunks, so it only gets the flow where all are there. */
    private void runOnHost(Flow flow) {
        BlockPos pos = BlockPos.of(flow.position());
        if (!this.host.isTicking(ChunkPos.pack(pos)) || !this.host.isSurrounded(pos)) {
            this.handBack(flow);
            return;
        }

        this.leftToMinecraft = true;
        try {
            this.host.tick(pos, flow.type());
        } finally {
            this.leftToMinecraft = false;
        }
        this.solvedByHost.increment();
    }

    private void handBack(Flow flow) {
        this.host.schedule(BlockPos.of(flow.position()), flow.type());
        this.handedBack.increment();
    }

    private void sendWaiting(FlowRules rules) {
        for (int left = this.waiting.size(); left > 0 && this.sent.size() < MAX_TURNS; left--) {
            long section = this.waiting.firstLongKey();
            Long2ObjectLinkedOpenHashMap<Flow> flows = this.waiting.getAndMoveToLast(section);
            if (this.sent.containsKey(section)) {
                continue;
            }

            if (!this.send(section, flows, rules)) {
                return;
            }
            if (flows.isEmpty()) {
                this.waiting.remove(section);
            }
        }
    }

    /** Returns false if the pool has no room. Then the flows wait on. */
    private boolean send(long section, Long2ObjectLinkedOpenHashMap<Flow> waitingFlows, FlowRules rules) {
        Flow[] flows = new Flow[Math.min(waitingFlows.size(), MAX_FLOWS)];
        int count = 0;
        for (Flow flow : waitingFlows.values()) {
            if (count == flows.length) {
                break;
            }
            flows[count++] = flow;
        }

        FlowTurn turn = new FlowTurn(this.solvers, section, flows, rules);
        int home = Math.floorMod(HashCommon.mix(section), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.ORDINARY, home, turn);
        if (handle == null) {
            if (!this.warnedOfFullPool && !this.turns.isClosed()) {
                this.warnedOfFullPool = true;
                LOGGER.warn("Vanadium's workers are full. Water and lava wait for room to flow");
            }
            return false;
        }

        for (Flow flow : flows) {
            waitingFlows.remove(flow.position());
        }
        this.waitingCount -= flows.length;
        this.sent.put(section, new Sent(turn, handle));
        handle.signal();
        return true;
    }

    /** For rules that no turn knows. */
    private void runWaiting() {
        long start = System.nanoTime();
        while (!this.waiting.isEmpty()) {
            long section = this.waiting.firstLongKey();
            Long2ObjectLinkedOpenHashMap<Flow> flows = this.waiting.getAndMoveToLast(section);
            Flow next = flows.get(flows.firstLongKey());
            this.runOnHost(next);

            // A block update can clear an area. On failure the save must still have the unfinished flows.
            if (flows.remove(next.position(), next)) {
                this.waitingCount--;
            }
            if (flows.isEmpty()) {
                this.waiting.remove(section, flows);
            }
            if (System.nanoTime() - start >= PUMP_NANOS) {
                return;
            }
        }
    }

    /** Whether a chunk, by packed position, has flows that aren't done. Asked for every chunk that is saved or goes. */
    public boolean hasFlows(long chunk) {
        if (this.isIdle()) {
            return false;
        }

        for (int y = this.minSectionY; y <= this.maxSectionY; y++) {
            long section = SectionPos.asLong(ChunkPos.getX(chunk), y, ChunkPos.getZ(chunk));
            if (this.sent.containsKey(section) || this.waiting.containsKey(section)) {
                return true;
            }
        }
        return false;
    }

    /** Adds those of one section, the oldest first. A block can have a flow that a turn has and a later one. */
    private void addFlows(long section, List<Flow> flows) {
        Sent solving = this.sent.get(section);
        if (solving != null) {
            flows.addAll(Arrays.asList(solving.turn.flows()));
        }
        Long2ObjectLinkedOpenHashMap<Flow> waitingFlows = this.waiting.get(section);
        if (waitingFlows != null) {
            flows.addAll(waitingFlows.values());
        }
    }

    /**
     * When a chunk goes, before it is saved for the last time. Its flows are scheduled ticks again, and a turn that has
     * them ends for nobody.
     *
     * @param chunk packed position
     */
    public void unload(long chunk) {
        for (int y = this.minSectionY; y <= this.maxSectionY; y++) {
            this.handBackSection(SectionPos.asLong(ChunkPos.getX(chunk), y, ChunkPos.getZ(chunk)));
        }
    }

    private void handBackSection(long section) {
        Sent solving = this.sent.remove(section);
        if (solving != null) {
            solving.handle.retire();
            for (Flow flow : solving.turn.flows()) {
                this.handBack(flow);
            }
        }

        Long2ObjectLinkedOpenHashMap<Flow> flows = this.waiting.remove(section);
        if (flows != null) {
            this.waitingCount -= flows.size();
            flows.values().forEach(this::handBack);
        }
    }

    /**
     * Adds the chunk's flows that aren't done to the ticks that are about to be saved with it, before those that come
     * later. Vanilla's queue has one tick at most for a block and fluid, but runs all that it finds in a save, so only
     * the first stays.
     */
    public void packFlows(ChunkPos pos, List<SavedTick<Fluid>> packed) {
        if (!this.hasFlows(pos.pack())) {
            return;
        }

        List<Flow> flows = new ArrayList<>();
        for (int y = this.minSectionY; y <= this.maxSectionY; y++) {
            this.addFlows(SectionPos.asLong(pos.x(), y, pos.z()), flows);
        }

        Set<SavedTick<?>> keys = new ObjectOpenCustomHashSet<>(SavedTick.UNIQUE_TICK_HASH);
        List<SavedTick<Fluid>> first = new ArrayList<>(flows.size());
        for (Flow flow : flows) {
            SavedTick<Fluid> tick = new SavedTick<>(flow.type(), BlockPos.of(flow.position()), 0, TickPriority.NORMAL);
            if (keys.add(tick)) {
                first.add(tick);
            }
        }
        packed.removeIf(keys::contains);
        packed.addAll(0, first);
    }

    /**
     * Forgets the flows in an area, as if they had never been scheduled. A turn that has one of them ends for nobody,
     * because the flows after it may have seen its changes. Those outside the area get another turn.
     */
    public void clear(BoundingBox area) {
        if (this.isIdle()) {
            return;
        }

        int minY = this.firstSectionY(area);
        int maxY = this.lastSectionY(area);
        for (int x = SectionPos.blockToSectionCoord(area.minX());
                x <= SectionPos.blockToSectionCoord(area.maxX()); x++) {
            for (int z = SectionPos.blockToSectionCoord(area.minZ());
                    z <= SectionPos.blockToSectionCoord(area.maxZ()); z++) {
                for (int y = minY; y <= maxY; y++) {
                    this.clearSection(SectionPos.asLong(x, y, z), area);
                }
            }
        }
    }

    private void clearSection(long section, BoundingBox area) {
        Sent solving = this.sent.get(section);
        if (solving != null && hasFlowIn(solving.turn.flows(), area)) {
            this.sent.remove(section);
            solving.handle.retire();
            Flow[] flows = solving.turn.flows();
            for (int i = flows.length - 1; i >= 0; i--) {
                this.putFirst(section, flows[i]);
            }
        }

        Long2ObjectLinkedOpenHashMap<Flow> flows = this.waiting.get(section);
        if (flows == null) {
            return;
        }
        int before = flows.size();
        flows.values().removeIf(flow -> isIn(flow, area));
        this.waitingCount -= before - flows.size();
        if (flows.isEmpty()) {
            this.waiting.remove(section);
        }
    }

    private static boolean hasFlowIn(Flow[] flows, BoundingBox area) {
        for (Flow flow : flows) {
            if (isIn(flow, area)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIn(Flow flow, BoundingBox area) {
        return area.isInside(BlockPos.getX(flow.position()), BlockPos.getY(flow.position()),
                BlockPos.getZ(flow.position()));
    }

    /** Of the sections in the area that the level has. */
    private int firstSectionY(BoundingBox area) {
        return Math.max(this.minSectionY, SectionPos.blockToSectionCoord(area.minY()));
    }

    private int lastSectionY(BoundingBox area) {
        return Math.min(this.maxSectionY, SectionPos.blockToSectionCoord(area.maxY()));
    }

    /**
     * Adds the flows in an area to the ticks that are about to be copied with it, as ticks that are due and before all
     * others. The flows themselves stay. Of two ticks for one block and fluid, the queue that gets them keeps the
     * first.
     */
    public void copyFlows(BoundingBox area, List<ScheduledTick<Fluid>> ticks) {
        if (this.isIdle()) {
            return;
        }

        List<Flow> flows = new ArrayList<>();
        int minY = this.firstSectionY(area);
        int maxY = this.lastSectionY(area);
        for (int x = SectionPos.blockToSectionCoord(area.minX());
                x <= SectionPos.blockToSectionCoord(area.maxX()); x++) {
            for (int z = SectionPos.blockToSectionCoord(area.minZ());
                    z <= SectionPos.blockToSectionCoord(area.maxZ()); z++) {
                for (int y = minY; y <= maxY; y++) {
                    this.addFlows(SectionPos.asLong(x, y, z), flows);
                }
            }
        }
        flows.removeIf(flow -> !isIn(flow, area));

        long gameTime = this.host.gameTime();
        long order = ticks.stream().mapToLong(ScheduledTick::subTickOrder).min().orElse(flows.size()) - flows.size();
        List<ScheduledTick<Fluid>> first = new ArrayList<>(flows.size());
        for (Flow flow : flows) {
            first.add(new ScheduledTick<>(flow.type(), BlockPos.of(flow.position()), gameTime, order++));
        }
        ticks.addAll(0, first);
    }

    /**
     * Before the level is saved for the last time: every flow that isn't done is a scheduled tick again. Waits for no
     * turn. Fluids are vanilla's afterwards. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;

        while (!this.sent.isEmpty()) {
            this.handBackSection(this.sent.firstLongKey());
        }
        while (!this.waiting.isEmpty()) {
            this.handBackSection(this.waiting.firstLongKey());
        }
        this.host.connect(null);
    }
}
