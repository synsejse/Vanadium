package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.entity.ConspicuousItems;
import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.MobVisibility;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * {@link PlayerPositions} and the reordered search give the players that vanilla's methods give, for all kinds of
 * players and questions.
 */
final class PlayerPositionsChecks {
    private static final int PLAYERS = 60;
    private static final int ROUNDS = 600;

    /** The round before which some players put on what mobs see from further away. */
    private static final int SIGNS_ROUND = 400;
    private static final double GROUND = 200;

    /** Chunks around the origin in which mobs may spawn or not: past the spawn distance of all players. */
    private static final int SPAWNING_RADIUS = 12;

    /** Vanilla's own test of one player and one chunk. */
    private static final Method SPAWNS_NEAR = Reflection.method(ChunkMap.class, "playerIsCloseEnoughForSpawning",
            ServerPlayer.class, ChunkPos.class);

    /** A player without a connection, in a mode of the test's choice. */
    private static final class Unconnected extends ServerPlayer {
        private final GameType mode;

        Unconnected(ServerLevel level, String name, GameType mode) {
            super(level.getServer(), level, new GameProfile(UUID.randomUUID(), name),
                    ClientInformation.createDefault());
            this.mode = mode;
        }

        @Override
        public GameType gameMode() {
            return this.mode;
        }
    }

    private final ServerLevel level;
    private final PlayerPositionsAccess access;
    private final SplittableRandom random = new SplittableRandom(26);
    private final List<ServerPlayer> players = new ArrayList<>();

    /** Who asks. */
    private final Zombie zombie;

    private final List<TargetingConditions> conditions = List.of(
            TargetingConditions.forCombat().range(20),
            TargetingConditions.forCombat().range(35).ignoreLineOfSight(),
            TargetingConditions.forNonCombat().range(10).ignoreLineOfSight()
                    .selector((target, _) -> target.getMainHandItem().is(Items.WHEAT)),
            TargetingConditions.forNonCombat().range(1),
            TargetingConditions.forNonCombat().ignoreLineOfSight());

    PlayerPositionsChecks(ServerLevel level) {
        this.level = level;
        this.access = (PlayerPositionsAccess) level;
        this.zombie = new Zombie(EntityTypes.ZOMBIE, level);
    }

    void run() {
        this.createPlayers();
        check(this.access.vanadium$playerPositions() == null, "positions outlived their frame");
        check(!ConspicuousItems.exist(), "an item already extends the range at which mobs see");
        List<ServerPlayer> present = List.copyOf(this.level.players());
        this.level.players().addAll(this.players);
        int found = 0;
        try {
            for (int round = 0; round < ROUNDS; round++) {
                if (round == SIGNS_ROUND) {
                    this.wearSigns();
                }
                found += this.compareAnswers(round);
            }
            this.compareSpawning();
        } finally {
            ConspicuousItems.setExist(false);
            this.access.vanadium$setPlayerPositions(null);
            this.level.players().clear();
            this.level.players().addAll(present);
        }
        check(found > 1000, "only " + found + " questions had an answer");
        System.out.println("PLAYER_POSITIONS_CHECKS_PASSED found=" + found);
    }

    private void createPlayers() {
        GameType[] modes = GameType.values();
        for (int i = 0; i < PLAYERS; i++) {
            ServerPlayer player = new Unconnected(this.level, "Placed" + i, modes[i % 4]);
            player.setPos(this.random.nextDouble(-40, 40), GROUND + this.random.nextInt(4),
                    this.random.nextDouble(-40, 40));
            player.setShiftKeyDown(this.random.nextInt(4) == 0);
            player.setInvisible(this.random.nextInt(5) == 0);
            if (this.random.nextInt(3) == 0) {
                player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WHEAT));
            }
            if (this.random.nextInt(8) == 0) {
                player.setHealth(0);
            }
            this.players.add(player);
        }
    }

    private void wearSigns() {
        // From three times as far.
        ItemStack sign = new ItemStack(Items.CARVED_PUMPKIN);
        sign.set(DataComponents.MOB_VISIBILITY, new MobVisibility(HolderSet.direct(this.zombie.typeHolder()), 3));
        check(ConspicuousItems.exist(), "nobody noticed an item that extends the range at which mobs see");
        for (ServerPlayer player : this.players) {
            if (this.random.nextInt(3) == 0) {
                player.setItemSlot(EquipmentSlot.HEAD, sign.copy());
            }
        }
    }

    /** @return how many of the zombie's questions were answered with a player */
    private int compareAnswers(int round) {
        this.zombie.setPos(this.random.nextDouble(-50, 50), GROUND + this.random.nextInt(4),
                this.random.nextDouble(-50, 50));
        double range = round % 4 == 0 ? -1 : this.random.nextDouble(1, 30);
        TargetingConditions asked = this.conditions.get(round % this.conditions.size());
        List<@Nullable Object> vanilla = Fixtures.withVanillaPaths(() -> this.answers(range, asked));

        // Without positions only the order of the tests differs.
        List<@Nullable Object> reordered = this.answers(range, asked);
        check(reordered.equals(vanilla),
                () -> "round " + round + " without positions: " + reordered + " instead of " + vanilla);

        this.access.vanadium$setPlayerPositions(new PlayerPositions(this.level.players()));
        List<@Nullable Object> answers = this.answers(range, asked);
        this.access.vanadium$setPlayerPositions(null);
        check(answers.equals(vanilla), () -> "round " + round + ": " + answers + " instead of " + vanilla);

        return (int) answers.stream().filter(Player.class::isInstance).count();
    }

    /** For whom mobs spawn in chunks near all, some and none of the players. */
    private void compareSpawning() {
        PlayerPositions positions = new PlayerPositions(this.players);
        ChunkMap map = this.level.getChunkSource().chunkMap;
        int near = 0;
        for (ChunkPos chunk : ChunkPos.rangeClosed(new ChunkPos(0, 0), SPAWNING_RADIUS).toList()) {
            int next = positions.nextCloseForSpawning(0, chunk.x(), chunk.z());
            for (int i = 0; i < this.players.size(); i++) {
                boolean isNear = Reflection.call(SPAWNS_NEAR, map, this.players.get(i), chunk);
                check((next == i) == isNear, this.players.get(i) + (isNear ? " is" : " isn't") + " near " + chunk);
                if (isNear) {
                    near++;
                    next = positions.nextCloseForSpawning(i + 1, chunk.x(), chunk.z());
                }
            }
            check(next == -1, "more players than there are near " + chunk);
        }
        check(near > 0, "no player is near a chunk");
    }

    private List<@Nullable Object> answers(double range, TargetingConditions asked) {
        double x = this.zombie.getX();
        double y = this.zombie.getY();
        double z = this.zombie.getZ();

        return Arrays.asList(
                this.level.getNearestPlayer(x, y, z, range, false),
                this.level.getNearestPlayer(x, y, z, range, true),
                this.level.getNearestPlayer(x, y, z, range, null),
                this.level.getNearestPlayer(this.zombie, range),
                this.level.getNearestPlayer(x, y, z, range, EntitySelector.LIVING_ENTITY_STILL_ALIVE),
                this.level.hasNearbyAlivePlayer(x, y, z, range),
                this.level.getNearestPlayer(asked, this.zombie),
                this.level.getNearestPlayer(asked, this.zombie, x, this.zombie.getEyeY(), z),
                this.level.getNearestPlayer(asked, x, y, z),
                this.level.getNearestEntity(this.players, asked, this.zombie, x, y, z));
    }
}
