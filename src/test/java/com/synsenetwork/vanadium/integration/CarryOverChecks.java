package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.IntSummaryStatistics;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * With more to tick than fits into a frame, pigs and block entities take turns, each as often as the others, while the
 * player ticks every time; with {@code carryOver} off everything ticks every time.
 */
final class CarryOverChecks {
    /** On eight threads 100 ms a frame. */
    private static final int PIGS = 400;
    private static final long PIG_NANOS = 2_000_000;

    /** All on the server thread: 60 ms a frame. */
    private static final int BLOCK_ENTITIES = 1_500;
    private static final long BLOCK_ENTITY_NANOS = 40_000;

    private static final int FRAMES = 40;
    private static final int FRAMES_WITHOUT = 5;

    /** Counts its ticks. */
    private static final class Player extends ServerPlayer {
        private int ticks;

        Player(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
            super(server, level, profile, information);
        }

        @Override
        public void tick() {
            this.ticks++;
            super.tick();
        }
    }

    /** Takes {@link #PIG_NANOS} to tick, and does nothing else. */
    private static final class SlowPig extends Pig {
        private final AtomicInteger ticks = new AtomicInteger();

        SlowPig(ServerLevel level) {
            super(EntityTypes.PIG, level);
        }

        @Override
        public void tick() {
            this.ticks.incrementAndGet();
            spin(PIG_NANOS);
        }
    }

    /** Takes {@link #BLOCK_ENTITY_NANOS} to tick, and does nothing else. */
    private static final class SlowBlockEntity implements TickingBlockEntity {
        private final BlockPos pos;
        private int ticks;
        private boolean removed;

        SlowBlockEntity(BlockPos pos) {
            this.pos = pos;
        }

        @Override
        public void tick() {
            this.ticks++;
            spin(BLOCK_ENTITY_NANOS);
        }

        @Override
        public boolean isRemoved() {
            return this.removed;
        }

        @Override
        public BlockPos getPos() {
            return this.pos;
        }

        @Override
        public String getType() {
            return "vanadium:carry_over_check";
        }
    }

    /** What had ticked how often at some time. */
    private record Counts(int frames, int player, int[] pigs, int[] blockEntities) {
    }

    private final ServerLevel level;
    private final Vec3 spot;

    /** Not where the player is: a crowd squashes what stands in it. */
    private final Vec3 crowd;
    private final List<SlowPig> pigs = new ArrayList<>();
    private final List<SlowBlockEntity> blockEntities = new ArrayList<>();
    private TestPlayer client;
    private Counts before;

    CarryOverChecks(ServerLevel level) {
        this.level = level;
        this.spot = Vec3.atBottomCenterOf(level.getRespawnData().pos().atY(200));
        this.crowd = this.spot.add(6, 0, 0);
    }

    void schedule(TickedChecks checks) {
        this.scheduleCrowd(checks);
        checks.then("carry-over: count from here", () -> this.before = this.count());
        checks.awaitAsync("carry-over: " + FRAMES + " frames", FRAMES, () ->
                this.level.getServer().getTickCount() - this.before.frames == FRAMES);

        checks.then("carry-over: they took turns", () -> {
            // This step's own frame, for which the server sprints and waits for nothing, belongs to all of them.
            Counts now = this.count();
            int frames = now.frames - this.before.frames;
            int playerTicks = now.player - this.before.player;
            check(playerTicks == frames, "the player ticked " + playerTicks + " times in " + frames + " frames");
            checkTurns("pigs", ticks(this.before.pigs, now.pigs), frames);
            checkTurns("block entities", ticks(this.before.blockEntities, now.blockEntities), frames);
            Vanadium.config().carryOver = false;
            this.before = now;
        });

        checks.awaitAsync("carry-over: without it", FRAMES_WITHOUT, () ->
                this.level.getServer().getTickCount() - this.before.frames == FRAMES_WITHOUT);

        checks.then("carry-over: without it nothing waits", () -> {
            Vanadium.config().carryOver = true;
            Counts now = this.count();
            int frames = now.frames - this.before.frames;
            check(now.player - this.before.player == frames, "the player missed a tick");
            IntSummaryStatistics pigTicks = ticks(this.before.pigs, now.pigs);
            check(pigTicks.getMin() == frames && pigTicks.getMax() == frames, "a pig missed a tick");
            IntSummaryStatistics blockEntityTicks = ticks(this.before.blockEntities, now.blockEntities);
            check(blockEntityTicks.getMin() == frames && blockEntityTicks.getMax() == frames,
                    "a block entity missed a tick");
            for (SlowPig pig : this.pigs) {
                pig.discard();
            }
            for (SlowBlockEntity blockEntity : this.blockEntities) {
                blockEntity.removed = true;
            }
            this.client.close();
        });
    }

    private void scheduleCrowd(TickedChecks checks) {
        BlockPos pos = BlockPos.containing(this.crowd);

        checks.then("carry-over: a player joins", () -> {
            this.client = TestPlayer.joinRecording(this.level, "Unhindered", this.spot, Player::new);
            this.client.player().getAbilities().mayfly = true;
            this.client.player().getAbilities().flying = true;
        });

        checks.awaitAsync("carry-over: the player's client has loaded", 100, () ->
                this.client.player().connection.hasClientLoaded() && this.level.isPositionEntityTicking(pos));

        checks.then("carry-over: more pigs and block entities come than a frame has time for", () -> {
            check(Vanadium.config().carryOver, "carryOver is off");
            for (int i = 0; i < PIGS; i++) {
                SlowPig pig = new SlowPig(this.level);
                pig.setPersistenceRequired();
                pig.setPos(this.crowd);
                check(this.level.addFreshEntity(pig), "a pig was not added");
                this.pigs.add(pig);
            }
            for (int i = 0; i < BLOCK_ENTITIES; i++) {
                SlowBlockEntity blockEntity = new SlowBlockEntity(pos);
                this.level.addBlockEntityTicker(blockEntity);
                this.blockEntities.add(blockEntity);
            }
        });

        checks.awaitAsync("carry-over: the frame learns what they cost", 150, () ->
                this.pigs.stream().allMatch(pig -> pig.ticks.get() >= 3));
    }

    private Counts count() {
        return new Counts(this.level.getServer().getTickCount(), ((Player) this.client.player()).ticks,
                this.pigs.stream().mapToInt(pig -> pig.ticks.get()).toArray(),
                this.blockEntities.stream().mapToInt(blockEntity -> blockEntity.ticks).toArray());
    }

    /** How often each of them ticked between two counts. */
    private static IntSummaryStatistics ticks(int[] before, int[] now) {
        IntSummaryStatistics ticks = new IntSummaryStatistics();
        for (int i = 0; i < now.length; i++) {
            ticks.accept(now[i] - before[i]);
        }
        return ticks;
    }

    private static void checkTurns(String what, IntSummaryStatistics ticks, int frames) {
        check(ticks.getAverage() < frames * 0.9,
                "the " + what + " had time to tick " + ticks.getAverage() + " times in " + frames + " frames");
        check(ticks.getMin() >= 2 && ticks.getMax() - ticks.getMin() <= 2,
                "some " + what + " ticked " + ticks.getMin() + " times, others " + ticks.getMax() + " times");
        System.out.println("CARRY_OVER_CHECKS_PASSED " + what + " ticked " + ticks.getMin() + " to " + ticks.getMax()
                + " times in " + frames + " frames");
    }

    private static void spin(long nanos) {
        long until = System.nanoTime() + nanos;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }
}
