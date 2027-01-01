package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.poi.PoiProbes;
import com.synsenetwork.vanadium.poi.ProbeGate;
import com.synsenetwork.vanadium.poi.ProbeProgress;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two villagers, each in a pen with a bed. While the probe that has found the first one's way is held on a worker, the
 * second one gets its bed. The held answer then claims nothing if its bed was broken meanwhile, not even a bed placed
 * again at the same position, and nothing for a villager that has died. Each time the free bed still has its ticket,
 * and whoever asks anew gets it.
 */
final class PoiChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** North-western corners of the pens, in blocks from the floor. Both are in the chunk 4, 3. */
    private static final BlockPos PEN = new BlockPos(65, 0, 52);
    private static final BlockPos NEIGHBOUR_PEN = new BlockPos(72, 0, 52);

    /** From a pen's corner to the opposite one, with walls that no villager jumps over, not from the bed either. */
    private static final BlockPos PEN_SIZE = new BlockPos(4, 1, 5);

    /** From a pen's corner. The foot of the bed is north of its head. */
    private static final BlockPos BED_HEAD = new BlockPos(2, 0, 4);
    private static final BlockPos VILLAGER = new BlockPos(2, 0, 1);

    /** Vanilla's, in blocks: how far a villager looks for beds and job sites. */
    private static final int SCAN_RANGE = 48;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_poi_checks", "release");

    /** Holds the first way that is found for one villager, and lets all others pass. */
    private static final class HeldAnswer implements ProbeGate {
        private final UUID villager;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldAnswer(UUID villager) {
            this.villager = villager;
        }

        @Override
        public void found(UUID villager) {
            if (!villager.equals(this.villager) || !this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held probe was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held probe was interrupted", e);
            }
        }
    }

    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final BlockPos pen;
    private final BlockPos neighbourPen;
    private final List<Villager> villagers = new ArrayList<>();

    /** Of the current part. The villager is the one in the first pen. */
    private HeldAnswer hold = new HeldAnswer(new UUID(0, 0));
    private ProbeProgress before = new ProbeProgress(0, 0, 0, 0);
    private @Nullable Villager villager;
    private @Nullable Villager neighbour;
    private @Nullable PoiRecord oldRecord;

    /** @param independence has the players who keep the pens' chunk ticking */
    PoiChecks(MinecraftServer server, IndependenceChecks independence) {
        this.independence = independence;
        this.level = server.overworld();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.pen = PEN.above(groundY);
        this.neighbourPen = NEIGHBOUR_PEN.above(groundY);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    void schedule(TickedChecks checks) {
        checks.await("beds: the pens' chunk ticks", LIMIT, () -> {
            this.independence.clients().forEach(client -> client.view().checkConnected());
            return this.level.isPositionEntityTicking(this.pen)
                    && this.level.isPositionEntityTicking(this.neighbourPen);
        });
        checks.then("beds: build the pens", () -> {
            // Another free place would begin probes that the steps take for those of the beds.
            check(this.level.getPoiManager().getInRange(_ -> true, this.pen, SCAN_RANGE, PoiManager.Occupancy.ANY)
                    .findAny().isEmpty(), "there is a bed, job site or bell near the pens");
            this.buildWalls(this.pen, Blocks.STONE.defaultBlockState());
            this.buildWalls(this.neighbourPen, Blocks.STONE.defaultBlockState());
            this.placeBed(this.pen);
            this.placeBed(this.neighbourPen);
        });
        this.awaitFreeBed(checks, "beds: the first bed has a ticket", this.pen);
        this.awaitFreeBed(checks, "beds: the second bed has a ticket", this.neighbourPen);

        this.scheduleNeighbour(checks);
        this.scheduleBrokenBed(checks);
        this.scheduleReplacedBed(checks);
        this.scheduleDeath(checks);
        checks.then("beds: remove the villagers and the pens", this::clear);
    }

    private void scheduleNeighbour(TickedChecks checks) {
        checks.then("held probe: add a villager", () -> {
            Villager first = this.createVillager(this.pen);
            this.villager = first;
            this.hold(first);
            this.add(first);
        });
        this.awaitHeld(checks, "held probe");
        checks.then("held probe: add a neighbour", () -> {
            Villager second = this.createVillager(this.neighbourPen);
            this.neighbour = second;
            this.add(second);
        });
        checks.await("held probe: the neighbour gets its bed meanwhile", LIMIT, () ->
                this.hasClaimed(this.neighbour, this.neighbourPen));
        checks.then("held probe: nothing has happened to the first bed", this::checkUnclaimed);
    }

    /** The probe that the neighbour has overtaken has found a bed that is gone when its answer comes. */
    private void scheduleBrokenBed(TickedChecks checks) {
        checks.then("broken bed: break the bed", () -> this.breakBed(this.pen));
        checks.await("broken bed: its record is gone", LIMIT, () -> this.record(this.pen) == null);
        checks.then("broken bed: release the probe", () -> {
            this.before = this.probes().progress();
            this.hold.released.countDown();
        });
        this.awaitRefused(checks, "broken bed");
        checks.then("broken bed: nobody has it", () -> {
            check(homeOf(this.villager) == null, "the villager has a bed that is broken");
            check(this.record(this.pen) == null, "the broken bed has come back");
        });
    }

    /** The same position, type and block, so only the record itself can tell that the answer is about another bed. */
    private void scheduleReplacedBed(TickedChecks checks) {
        checks.then("replaced bed: place a bed", () -> {
            this.hold(Objects.requireNonNull(this.villager));
            this.placeBed(this.pen);
        });
        this.awaitHeld(checks, "replaced bed");
        checks.then("replaced bed: break it", () -> {
            this.oldRecord = Objects.requireNonNull(this.record(this.pen), "the bed has no record");
            this.breakBed(this.pen);
        });
        checks.await("replaced bed: its record is gone", LIMIT, () -> this.record(this.pen) == null);
        checks.then("replaced bed: place another one", () -> this.placeBed(this.pen));
        this.awaitFreeBed(checks, "replaced bed: the other one has a ticket", this.pen);
        checks.then("replaced bed: release the probe", () -> {
            check(this.record(this.pen) != this.oldRecord, "the other bed has the old record, which tells nothing");
            this.before = this.probes().progress();
            this.hold.released.countDown();
        });
        this.awaitRefused(checks, "replaced bed");
        // In the tick of the refusal: the next probe's answer counts in a later one at the earliest.
        checks.await("replaced bed: the villager gets the other one with a probe of its own", LIMIT, () ->
                this.hasClaimed(this.villager, this.pen));
        checks.then("replaced bed: that was another claim", () ->
                check(this.probes().progress().claimed() > this.before.claimed(), "the bed was claimed by no probe"));
    }

    private void scheduleDeath(TickedChecks checks) {
        checks.then("dead villager: kill the one that has the bed", () -> this.kill(this.villager));
        this.awaitFreeBed(checks, "dead villager: the bed is free again", this.pen);
        checks.then("dead villager: add another one", () -> {
            Villager next = this.createVillager(this.pen);
            this.villager = next;
            this.hold(next);
            this.add(next);
        });
        this.awaitHeld(checks, "dead villager");
        checks.then("dead villager: kill it", () -> {
            this.before = this.probes().progress();
            this.kill(this.villager);
        });
        checks.await("dead villager: its probe is dropped while it is held", LIMIT, () ->
                this.probes().progress().dropped() > this.before.dropped());
        checks.then("dead villager: release the probe and add a newcomer", () -> {
            this.checkUnclaimed();
            this.hold.released.countDown();
            Villager newcomer = this.createVillager(this.pen);
            this.villager = newcomer;
            this.add(newcomer);
        });
        checks.await("dead villager: the newcomer gets the bed", LIMIT, () -> this.hasClaimed(this.villager, this.pen));
    }

    /** From now on. */
    private void hold(Villager villager) {
        this.hold = new HeldAnswer(villager.getUUID());
        this.probes().setGate(this.hold);
    }

    private void awaitHeld(TickedChecks checks, String part) {
        checks.await(part + ": a way for the villager is held", LIMIT, () -> this.hold.worker.get() != null);
        checks.then(part + ": a worker of Vanadium has found it", () -> {
            VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
            check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == this.hold.worker.get()),
                    "the way wasn't searched in a turn");
            this.checkUnclaimed();
        });
    }

    private void awaitRefused(TickedChecks checks, String part) {
        checks.await(part + ": the answer is refused", LIMIT, () -> {
            ProbeProgress now = this.probes().progress();
            if (now.refused() == this.before.refused()) {
                check(homeOf(this.villager) == null, "the villager got a bed from an old answer");
                // The released probe is the only one. If it ends in another way, no refusal follows.
                check(now.unreachable() == this.before.unreachable() && now.dropped() == this.before.dropped(),
                        () -> "the held way was not refused: " + this.before + " became " + now);
                return false;
            }
            check(now.claimed() == this.before.claimed(), "a bed was claimed with an old answer");
            check(homeOf(this.villager) == null, "the villager has a bed after a refusal");
            PoiRecord record = this.record(this.pen);
            check(record == null || record.hasSpace(), "the refused answer has taken a ticket");
            return true;
        });
    }

    private void awaitFreeBed(TickedChecks checks, String label, BlockPos pen) {
        checks.await(label, LIMIT, () -> {
            PoiRecord record = this.record(pen);
            return record != null && record.hasSpace();
        });
    }

    /** The first bed has its ticket, and the villager in its pen has none. */
    private void checkUnclaimed() {
        check(homeOf(this.villager) == null, "the villager has a bed while its probe is held");
        PoiRecord record = this.record(this.pen);
        check(record != null && record.hasSpace(), "a held probe has reserved the bed");
    }

    private boolean hasClaimed(@Nullable Villager villager, BlockPos pen) {
        GlobalPos home = homeOf(villager);
        if (home == null) {
            return false;
        }
        check(home.equals(GlobalPos.of(this.level.dimension(), pen.offset(BED_HEAD))),
                () -> "the villager has a bed at " + home);
        PoiRecord record = this.record(pen);
        check(record != null && !record.hasSpace(), "the villager's bed can be claimed again");
        return true;
    }

    private static @Nullable GlobalPos homeOf(@Nullable Villager villager) {
        return Objects.requireNonNull(villager).getBrain().getMemory(MemoryModuleType.HOME).orElse(null);
    }

    /** Of the bed in a pen, or null if there is none. */
    private @Nullable PoiRecord record(BlockPos pen) {
        BlockPos head = pen.offset(BED_HEAD);
        return this.level.getPoiManager().getInRange(_ -> true, head, 1, PoiManager.Occupancy.ANY)
                .filter(record -> record.getPos().equals(head)).findAny().orElse(null);
    }

    private Villager createVillager(BlockPos pen) {
        Villager villager = Objects.requireNonNull(EntityTypes.VILLAGER.create(this.level, EntitySpawnReason.COMMAND));
        BlockPos place = pen.offset(VILLAGER);
        villager.snapTo(place.getX() + 0.5, place.getY(), place.getZ() + 0.5, 0, 0);
        villager.setPersistenceRequired();
        return villager;
    }

    private void add(Villager villager) {
        this.villagers.add(villager);
        check(this.level.addFreshEntity(villager), "a villager was not added");
    }

    private void kill(@Nullable Villager villager) {
        Objects.requireNonNull(villager).kill(this.level);
        check(!villager.isAlive(), "the villager has survived");
    }

    private void placeBed(BlockPos pen) {
        BlockPos head = pen.offset(BED_HEAD);
        BlockState bed = Blocks.BED.red().defaultBlockState()
                .setValue(HorizontalDirectionalBlock.FACING, Direction.SOUTH);
        this.level.setBlockAndUpdate(head.north(), bed.setValue(BlockStateProperties.BED_PART, BedPart.FOOT));
        this.level.setBlockAndUpdate(head, bed.setValue(BlockStateProperties.BED_PART, BedPart.HEAD));
        check(this.level.getBlockState(head).is(Blocks.BED.red())
                && this.level.getBlockState(head.north()).is(Blocks.BED.red()), "the bed was not placed");
    }

    private void breakBed(BlockPos pen) {
        BlockPos head = pen.offset(BED_HEAD);
        this.level.setBlockAndUpdate(head, Blocks.AIR.defaultBlockState());
        // Vanilla has removed it already, unless a mod keeps it.
        this.level.setBlockAndUpdate(head.north(), Blocks.AIR.defaultBlockState());
    }

    private void buildWalls(BlockPos pen, BlockState state) {
        for (BlockPos pos : BlockPos.betweenClosed(pen, pen.offset(PEN_SIZE))) {
            boolean isWall = pos.getX() == pen.getX() || pos.getX() == pen.getX() + PEN_SIZE.getX()
                    || pos.getZ() == pen.getZ() || pos.getZ() == pen.getZ() + PEN_SIZE.getZ();
            if (isWall) {
                this.level.setBlockAndUpdate(pos.immutable(), state);
            }
        }
    }

    private void clear() {
        this.probes().setGate(ProbeGate.OPEN);
        this.villagers.forEach(Entity::discard);
        for (BlockPos pen : List.of(this.pen, this.neighbourPen)) {
            this.breakBed(pen);
            this.buildWalls(pen, Blocks.AIR.defaultBlockState());
        }
    }

    private PoiProbes probes() {
        return Objects.requireNonNull(PoiProbes.of(this.level), "no workers search for the level's villagers");
    }
}
