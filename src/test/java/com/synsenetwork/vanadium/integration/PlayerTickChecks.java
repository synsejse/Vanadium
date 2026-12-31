package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.TestPlayer;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stat;
import net.minecraft.stats.Stats;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Players tick in the entity wave, once per tick: several who stand on one spot share out what lies there without
 * losing or doubling any of it, leave a chest and a bed they shared as they found them, follow a camera, and can fail
 * or be kicked there.
 */
final class PlayerTickChecks {
    private static final int PLAYERS = 8;
    private static final int COUNTED_TICKS = 10;
    private static final int ROUNDS = 40;
    private static final int ITEMS = 12;

    /** A player takes an orb every third tick at most. */
    private static final int ORBS = 2;
    private static final int ORB_EXPERIENCE = 3;
    private static final long EARLY_NANOS = 10_000_000;

    /** Counts its ticks, and runs {@link #next} in one of them. */
    private static final class Player extends ServerPlayer {
        private int ticks;
        private int outsideWave;
        private @Nullable Runnable next;
        private long actedAt;

        /** Whether the chunks around it changed while other entities ticked. */
        private boolean movedInWave;

        Player(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
            super(server, level, profile, information);
        }

        @Override
        public void setLastSectionPos(SectionPos position) {
            if (CurrentWave.isInWave()) {
                this.movedInWave = true;
            }
            super.setLastSectionPos(position);
        }

        @Override
        public void resetLastActionTime() {
            this.actedAt = System.nanoTime();
            super.resetLastActionTime();
        }

        @Override
        public void doTick() {
            this.ticks++;
            if (!LiveServer.vanadium().interactions().isActive()) {
                this.outsideWave++;
            }
            super.doTick();
            Runnable action = this.next;
            this.next = null;
            if (action != null) {
                action.run();
            }
        }
    }

    /** A player's ticks, by its own count and by its statistics. */
    private record Count(int ticks, int played) {
        Count next() {
            return new Count(this.ticks + 1, this.played + 1);
        }
    }

    private final ServerLevel level;
    private final Interactions interactions = LiveServer.vanadium().interactions();
    private final long unprotected = this.interactions.unprotectedWrites();
    private final SplittableRandom random = new SplittableRandom(28);

    /** Where the players stand. */
    private final BlockPos pos;
    private final Vec3 spot;
    private final ChunkPos chunk;
    private final List<TestPlayer> clients = new ArrayList<>();

    /** What {@link #count} gave a tick ago. */
    private List<Count> before = List.of();
    private int countedTicks;

    private final List<Entity> lying = new ArrayList<>();
    private int dropped;
    private int experience;
    private int rounds;
    private int waited;

    private TestPlayer builder;

    /** Of the last block that the builder broke. */
    private int sequence;

    /** What the builder's client had received when the tick after it began. */
    private List<Packet<?>> received = List.of();

    /** How long before that tick the server handled it. */
    private long earlyNanos;

    private ArmorStand camera;
    private List<TestPlayer> leaving;

    PlayerTickChecks(ServerLevel level) {
        this.level = level;
        this.pos = level.getRespawnData().pos().atY(200);
        this.spot = Vec3.atBottomCenterOf(this.pos);
        this.chunk = ChunkPos.containing(this.pos);
    }

    void schedule(TickedChecks checks) {
        checks.then("player ticks: players gather on one spot", () -> {
            // The chunk would unload under them once if the last players around have just left.
            this.level.setChunkForced(this.chunk.x(), this.chunk.z(), true);
            check(this.level.noCollision(AABB.ofSize(this.spot, 4, 4, 4)), this.spot + " is not free");
            this.fillFloor(Blocks.STONE);
            for (int i = 0; i < PLAYERS; i++) {
                this.clients.add(TestPlayer.joinAnswering(this.level, "Ticker" + i, this.spot, Player::new));
            }
            for (Player player : this.players()) {
                player.setGameMode(GameType.SURVIVAL);
            }
        });

        checks.awaitAsync("player ticks: their clients have loaded", 150, () ->
                this.players().stream().allMatch(player -> player.connection.hasClientLoaded())
                        && this.level.isPositionEntityTicking(this.pos));
        this.scheduleOnce(checks);
        this.schedulePickups(checks);
        this.scheduleSharedBlocks(checks);
        this.scheduleOmens(checks);
        this.scheduleInput(checks);
        this.scheduleCamera(checks);
        this.scheduleLeaving(checks);

        checks.then("player ticks: clean up", () -> {
            check(this.interactions.unprotectedWrites() == this.unprotected, "a player's tick wrote unprotected");
            for (TestPlayer client : this.clients) {
                client.close();
            }
            this.fillFloor(Blocks.AIR);
            this.level.setChunkForced(this.chunk.x(), this.chunk.z(), false);
            System.out.println("PLAYER_TICK_CHECKS_PASSED players=" + PLAYERS + " items=" + this.dropped
                    + " experience=" + this.experience);
        });
    }

    private List<Player> players() {
        return this.clients.stream().map(client -> (Player) client.player()).toList();
    }

    /** Without a floor they are kicked for flying. */
    private void fillFloor(Block block) {
        BlockPos below = this.pos.below();
        for (BlockPos pos : BlockPos.betweenClosed(below.offset(-3, 0, -3), below.offset(3, 0, 3))) {
            this.level.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    private void scheduleOnce(TickedChecks checks) {
        checks.until("player ticks: each player ticks once per tick, in the wave", () -> {
            List<Count> now = this.count();
            if (this.countedTicks > 0) {
                check(now.equals(this.before.stream().map(Count::next).toList()),
                        "ticks and play time went from " + this.before + " to " + now);
            }
            this.before = now;
            for (Player player : this.players()) {
                player.outsideWave = 0;
            }
            this.countedTicks++;
            return this.countedTicks == COUNTED_TICKS;
        });

        checks.then("player ticks: none of them outside the wave", () ->
                check(this.players().stream().allMatch(player -> player.outsideWave == 0),
                        "a player ticked outside the wave"));
    }

    private List<Count> count() {
        Stat<Identifier> played = Stats.CUSTOM.get(Stats.PLAY_TIME);
        return this.players().stream()
                .map(player -> new Count(player.ticks, player.getStats().getValue(played))).toList();
    }

    private void schedulePickups(TickedChecks checks) {
        checks.until("player ticks: they pick up items and experience together", () -> {
            for (int i = 0; i < ITEMS; i++) {
                int count = this.random.nextInt(1, 9);
                this.dropped += count;
                ItemEntity item = new ItemEntity(this.level, this.spot.x, this.spot.y + 0.5, this.spot.z,
                        new ItemStack(Items.STONE, count), 0, 0, 0);
                item.setNoPickUpDelay();
                this.drop(item);
            }
            for (int i = 0; i < ORBS; i++) {
                this.experience += ORB_EXPERIENCE;
                this.drop(new ExperienceOrb(this.level, this.spot.x, this.spot.y + 0.5, this.spot.z, ORB_EXPERIENCE));
            }
            this.rounds++;
            return this.rounds == ROUNDS;
        });

        checks.until("player ticks: nothing is left to pick up", () -> {
            List<Entity> left = this.lying.stream().filter(entity -> !entity.isRemoved()).toList();
            this.waited++;
            check(this.waited < 200, () -> left.size() + " are left, such as " + left.getFirst() + " moving "
                    + left.getFirst().getDeltaMovement());
            return left.isEmpty();
        });

        checks.then("player ticks: every item and point was picked up once", () -> {
            int items = 0;
            int points = 0;
            int owners = 0;
            int counted = 0;
            for (Player player : this.players()) {
                int count = player.getInventory().countItem(Items.STONE);
                items += count;
                if (count > 0) {
                    owners++;
                }
                points += player.totalExperience;
                counted += player.getStats().getValue(Stats.ITEM_PICKED_UP.get(Items.STONE));
            }
            check(items == this.dropped, "the players have " + items + " of " + this.dropped + " items");
            check(points == this.experience,
                    "the players have " + points + " of " + this.experience + " experience points");
            check(owners > 1, "one player got everything");
            check(counted == this.dropped, "their statistics count " + counted + " of " + this.dropped + " items");
        });
    }

    private void drop(Entity entity) {
        entity.setDeltaMovement(Vec3.ZERO);
        check(this.level.addFreshEntity(entity), "could not add " + entity);
        this.lying.add(entity);
    }

    private void scheduleSharedBlocks(TickedChecks checks) {
        BlockPos chest = this.pos.east();
        BlockPos bed = this.pos.west();

        checks.then("player ticks: all open one chest", () -> {
            this.level.setBlockAndUpdate(chest, Blocks.CHEST.defaultBlockState());
            for (Player player : this.players()) {
                player.openMenu((ChestBlockEntity) this.level.getBlockEntity(chest));
            }
            int viewers = ChestBlockEntity.getOpenCount(this.level, chest);
            check(viewers == PLAYERS, viewers + " of " + PLAYERS + " opened it");
            for (Player player : this.players()) {
                player.teleportTo(this.spot.x + 20, this.spot.y, this.spot.z);
            }
        });

        checks.then("player ticks: too far from it, all have closed it", () -> {
            check(this.players().stream().allMatch(player -> player.containerMenu == player.inventoryMenu),
                    "a menu stayed open");
            int viewers = ChestBlockEntity.getOpenCount(this.level, chest);
            check(viewers == 0, "the chest counts " + viewers + " viewers");
            this.level.setBlockAndUpdate(bed, Blocks.BED.pick(DyeColor.RED).defaultBlockState());
            for (Player player : this.players()) {
                player.startSleeping(bed);
            }
            check(this.level.getBlockState(bed).getValue(BedBlock.OCCUPIED), "nobody sleeps in the bed");
        });

        checks.then("player ticks: by day, all have got up", () -> {
            check(this.players().stream().noneMatch(Player::isSleeping), "a player still sleeps");
            check(!this.level.getBlockState(bed).getValue(BedBlock.OCCUPIED), "the empty bed is taken");
            this.level.setBlockAndUpdate(chest, Blocks.AIR.defaultBlockState());
            this.level.setBlockAndUpdate(bed, Blocks.AIR.defaultBlockState());
        });
    }

    /** The raid begins once the wave is over. It takes its level from the omens, which have ended by then. */
    private void scheduleOmens(TickedChecks checks) {
        checks.then("player ticks: two players bring their omens to one village", () -> {
            check(this.level.getRaidAt(this.pos) == null, "there is a raid already");
            List<Player> players = this.players();
            for (int amplifier = 0; amplifier < 2; amplifier++) {
                Player player = players.get(amplifier);
                player.setRaidOmenPosition(this.pos);
                player.addEffect(new MobEffectInstance(MobEffects.RAID_OMEN, 1, amplifier));
            }
        });

        checks.then("player ticks: one raid begins with the level of both", () -> {
            Raid raid = Objects.requireNonNull(this.level.getRaidAt(this.pos), "there is no raid");
            // An omen brings one level more than its amplifier.
            check(raid.getRaidOmenLevel() == 1 + 2, "the raid has level " + raid.getRaidOmenLevel());
            check(this.players().stream().noneMatch(player -> player.hasEffect(MobEffects.RAID_OMEN)),
                    "an omen has not ended");
            raid.stop();
        });
    }

    /**
     * What arrives while the server waits is answered then; vanilla answers in the connection's part of the next tick.
     */
    private void scheduleInput(TickedChecks checks) {
        BlockPos block = this.pos.north(2);

        checks.then("player input: a builder joins", () -> {
            this.builder = TestPlayer.joinRecording(this.level, "Builder", this.spot, Player::new);
            this.builder.player().setGameMode(GameType.CREATIVE);
        });

        checks.awaitAsync("player input: the builder has the chunk", 100, () ->
                this.builder.player().connection.hasClientLoaded()
                        && this.builder.packets().stream().anyMatch(packet ->
                                packet instanceof ClientboundLevelChunkWithLightPacket sent
                                        && sent.x() == this.chunk.x() && sent.z() == this.chunk.z()));

        checks.awaitAsync("player input: a broken block is answered long before the next tick", 40, () -> {
            if (this.sequence > 0) {
                this.checkAnswer(block);
            }
            if (this.earlyNanos > EARLY_NANOS) {
                this.builder.close();
                return true;
            }

            this.level.setBlockAndUpdate(block, Blocks.STONE.defaultBlockState());
            this.builder.packets().clear();
            Player player = (Player) this.builder.player();
            player.next = () -> {
                this.received = List.copyOf(this.builder.packets());
                this.earlyNanos = System.nanoTime() - player.actedAt;
            };
            this.sequence++;
            this.builder.send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, block, Direction.UP, this.sequence));
            return false;
        });
    }

    private void checkAnswer(BlockPos block) {
        int acknowledged = this.indexOfReceived(packet -> packet instanceof ClientboundBlockChangedAckPacket ack
                && ack.sequence() == this.sequence);
        int changed = this.indexOfReceived(packet -> packet instanceof ClientboundBlockUpdatePacket update
                && update.getPos().equals(block) && update.getBlockState().isAir());
        check(acknowledged >= 0, "a tick started before the client had its answer");
        check(changed >= 0 && changed < acknowledged,
                "the block changed at " + changed + ", after its acknowledgement at " + acknowledged);
    }

    /** The first one's, or -1. */
    private int indexOfReceived(Predicate<Packet<?>> condition) {
        for (int i = 0; i < this.received.size(); i++) {
            if (condition.test(this.received.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private void scheduleCamera(TickedChecks checks) {
        checks.then("player ticks: a spectator looks through an armor stand's eyes", () -> {
            this.camera = new ArmorStand(this.level, this.spot.x, this.spot.y, this.spot.z);
            this.camera.setNoGravity(true);
            check(this.level.addFreshEntity(this.camera), "could not add " + this.camera);
            Player spectator = this.players().getFirst();
            spectator.setGameMode(GameType.SPECTATOR);
            spectator.setCamera(this.camera);
            this.camera.teleportTo(this.spot.x + 64, this.spot.y, this.spot.z);
        });

        checks.then("player ticks: the spectator's chunks have followed it", () -> {
            Player spectator = this.players().getFirst();
            check(spectator.getLastSectionPos().equals(SectionPos.of(this.camera)), "they are around "
                    + spectator.getLastSectionPos() + ", the armor stand is at " + this.camera.position());
            check(!spectator.movedInWave, "they changed while other entities ticked");
            spectator.setCamera(spectator);
            this.camera.discard();
        });
    }

    private void scheduleLeaving(TickedChecks checks) {
        checks.then("player ticks: one is kicked in its tick and one fails", () -> {
            this.leaving = List.copyOf(this.clients.subList(PLAYERS - 2, PLAYERS));
            this.clients.removeAll(this.leaving);
            Player kicked = (Player) this.leaving.getFirst().player();
            Player failing = (Player) this.leaving.getLast().player();
            kicked.next = () -> kicked.connection.disconnect(Component.literal("kicked in the wave"));
            failing.next = () -> {
                throw new IllegalStateException("a test player's tick fails");
            };
        });

        checks.awaitAsync("player ticks: both have left and the others tick on", 40, () ->
                this.leaving.stream().allMatch(client ->
                        this.level.getServer().getPlayerList().getPlayer(client.player().getUUID()) == null));
    }
}
