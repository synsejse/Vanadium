package com.synsenetwork.vanadium.roundtrip;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.MobTurns;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Finds the {@link RoundTripScene} as the unmodified server saved it, and changes it through v3's own turns: a cow
 * walks, a circuit switches on across a chunk border, a hopper fills a barrel, and a client walks and places a block.
 * The unmodified server looks for the results afterwards. Nothing is cleaned up.
 */
final class RoundTripChecks {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Terrain around the player is generated. */
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(90);

    /** The cow decides itself when it walks, every few seconds on average. */
    private static final Duration STROLL_LIMIT = Duration.ofSeconds(120);

    /** In blocks, more than a push or a turn on the spot. */
    private static final double STROLL = 1;

    private static final UUID COW = UUID.fromString(RoundTripScene.COW_ID);
    private static final Vec3 ARRIVAL =
            new Vec3(RoundTripScene.PLAYER_X, RoundTripScene.PLAYER_Y, RoundTripScene.PLAYER_Z);
    private static final Vec3 WALKED =
            new Vec3(RoundTripScene.WALKED_X, RoundTripScene.PLAYER_Y, RoundTripScene.PLAYER_Z);

    private final MinecraftServer server;
    private final ServerLevel level;

    /** Where the cow was once it had turns of its own, or null before. */
    private @Nullable Vec3 cowStart;
    private @Nullable TestClient client;

    /** Where the cow's last turn wanted to put it, or null before the first. Written by the worker of that turn. */
    private volatile @Nullable Vec3 cowPlanned;

    RoundTripChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
    }

    void schedule(TickedChecks checks) {
        checks.then("vanilla created the world", () -> {
            Set<String> brands = this.server.getWorldData().getKnownServerBrands();
            check(brands.contains("vanilla"), () -> "the world was only ever open on " + brands);
        });
        // The chunks' tickets are vanilla's, from the world's files.
        checks.await("the scene's chunks are loaded", GENERATION_LIMIT, () ->
                RoundTripScene.CORNER_BLOCKS.keySet().stream()
                        .allMatch(position -> this.level.isPositionEntityTicking(at(position))));
        checks.then("the scene is as vanilla saved it", this::checkCreated);

        checks.then("connect the player", () -> this.client = TestClient.connect(RoundTripScene.PLAYER,
                this.server.getPort(), this.server.registryAccess()));
        checks.await("the player is in the game", GENERATION_LIMIT, () -> this.isAt(ARRIVAL));
        checks.then("the player is as vanilla saved them", this::checkPlayer);

        // The player stays near the cow, as one without players nearby doesn't walk.
        checks.then("watch the cow's turns", () -> this.mobs().setGate((mob, _, planned) -> {
            if (mob.equals(COW)) {
                this.cowPlanned = planned;
            }
        }));
        checks.await("the cow has turns", LIMIT, () -> this.cowPlanned != null);
        checks.then("note where the cow is", () -> this.cowStart = this.cow().position());
        checks.then("pull the lever", () -> {
            BlockPos lever = at(RoundTripScene.LEVER);
            ((LeverBlock) Blocks.LEVER).pull(this.level.getBlockState(lever), this.level, lever, null);
        });
        checks.then("put a hopper with gold on the barrel", () -> {
            BlockPos hopper = at(RoundTripScene.HOPPER);
            this.level.setBlockAndUpdate(hopper, Blocks.HOPPER.defaultBlockState());
            this.container(RoundTripScene.HOPPER).setItem(0, new ItemStack(Items.GOLD_INGOT, RoundTripScene.GOLD));
        });
        checks.then("walk into the next chunk", () -> this.client().move(WALKED, 0, 0, true));
        checks.await("the player has walked", LIMIT, () -> this.isAt(WALKED));
        checks.then("place a block", () ->
                this.client().useItemOn(at(RoundTripScene.PLACED).below(), Direction.UP));

        checks.await("the block is placed", LIMIT, () ->
                this.level.getBlockState(at(RoundTripScene.PLACED)).is(Blocks.COBBLESTONE));
        checks.then("the block came from the player", () -> this.checkCobblestone(RoundTripScene.COBBLESTONE - 1));
        checks.await("the circuit is on", LIMIT, this::isPowered);
        checks.await("the barrel has the gold", LIMIT, this::hasGold);
        // Both the worker's plan and the live cow, which the world saves.
        checks.await("the cow has walked", STROLL_LIMIT, () -> this.hasStrolled(this.cowPlanned)
                && this.hasStrolled(this.cow().position()));

        checks.then("the player leaves", () -> this.client().close());
        checks.await("they are gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(RoundTripScene.PLAYER) == null);
        checks.then("let go of the cow's turns", () -> this.mobs().setGate(TurnGate.OPEN));
    }

    /** After a failure, before the server goes down. */
    void release() {
        this.mobs().setGate(TurnGate.OPEN);
        if (this.client != null) {
            this.client.close();
        }
    }

    private void checkCreated() {
        for (Map.Entry<String, String> block : RoundTripScene.CORNER_BLOCKS.entrySet()) {
            BlockState state = this.level.getBlockState(at(block.getKey()));
            check(state.equals(this.parse(block.getValue())), () -> "v3 finds " + state + " instead of " + block);
        }
        check(this.power() == 0, "the circuit is on before anybody has pulled the lever");

        ItemStack diamonds = this.container(RoundTripScene.BARREL).getItem(RoundTripScene.DIAMOND_SLOT);
        check(diamonds.is(Items.DIAMOND) && diamonds.getCount() == RoundTripScene.DIAMONDS
                && diamonds.getHoverName().getString().equals(RoundTripScene.DIAMOND_NAME),
                () -> "the barrel has " + diamonds);
        check(this.cow().entityTags().contains(RoundTripScene.COW_TAG), "the cow has lost its tag");
    }

    private BlockState parse(String block) {
        try {
            return BlockStateParser.parseForBlock(this.level.holderLookup(Registries.BLOCK), block, false).blockState();
        } catch (CommandSyntaxException e) {
            throw new IllegalArgumentException("no block: " + block, e);
        }
    }

    private void checkPlayer() {
        ServerPlayer player = this.player();
        check(player.experienceLevel == RoundTripScene.LEVEL, () -> "the player has level " + player.experienceLevel);
        AdvancementHolder advancement = Objects.requireNonNull(this.server.getAdvancements()
                .get(Identifier.parse(RoundTripScene.ADVANCEMENT)), "no such advancement");
        check(player.getAdvancements().getOrStartProgress(advancement).isDone(), "the player lacks the advancement");

        ItemStack pickaxe = player.getInventory().getItem(RoundTripScene.PICKAXE_SLOT);
        check(pickaxe.is(Items.DIAMOND_PICKAXE) && pickaxe.getDamageValue() == RoundTripScene.PICKAXE_DAMAGE,
                () -> "the player has " + pickaxe + " for a pickaxe");
        this.checkCobblestone(RoundTripScene.COBBLESTONE);
        ItemStack emeralds = player.getEnderChestInventory().getItem(RoundTripScene.EMERALD_SLOT);
        check(emeralds.is(Items.EMERALD) && emeralds.getCount() == RoundTripScene.EMERALDS,
                () -> "the ender chest has " + emeralds);
    }

    private void checkCobblestone(int count) {
        ItemStack stack = this.player().getInventory().getItem(RoundTripScene.COBBLESTONE_SLOT);
        check(stack.is(Items.COBBLESTONE) && stack.getCount() == count,
                () -> "the player has " + stack + " instead of " + count + " cobblestone");
    }

    /** What is saved from here on is what the other server has to find. */
    void checkChanged() {
        check(this.isPowered(), "the circuit did not stay on");
        check(this.hasGold(), "the gold did not stay in the barrel");
        check(this.level.getBlockState(at(RoundTripScene.PLACED)).is(Blocks.COBBLESTONE), "the placed block is gone");
        check(this.cow().isAlive(), "the cow has died");
    }

    private boolean hasStrolled(@Nullable Vec3 position) {
        return position != null && position.distanceTo(Objects.requireNonNull(this.cowStart)) >= STROLL;
    }

    private boolean isPowered() {
        return this.power() == RoundTripScene.LAST_POWER
                && this.level.getBlockState(at(RoundTripScene.LAMP)).getValue(RedstoneLampBlock.LIT);
    }

    /** At the end of the wire. */
    private int power() {
        return this.level.getBlockState(at(RoundTripScene.LAST_WIRE)).getValue(RedstoneWireBlock.POWER);
    }

    private boolean hasGold() {
        return this.container(RoundTripScene.BARREL).countItem(Items.GOLD_INGOT) == RoundTripScene.GOLD
                && this.container(RoundTripScene.HOPPER).isEmpty();
    }

    /** Whether the client has its chunks, and the server has the player at the same place. */
    private boolean isAt(Vec3 place) {
        ClientView view = this.client().view();
        view.checkConnected();
        ServerPlayer player = this.server.getPlayerList().getPlayerByName(RoundTripScene.PLAYER);
        return player != null && view.status() == ClientView.Status.READY
                && view.placement().position().equals(place) && player.position().equals(place);
    }

    private TestClient client() {
        return Objects.requireNonNull(this.client, "nobody has connected");
    }

    private ServerPlayer player() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(RoundTripScene.PLAYER),
                "the player is missing");
    }

    private Cow cow() {
        Entity entity = this.level.getEntity(COW);
        check(entity instanceof Cow, () -> "the cow is " + entity);
        return (Cow) entity;
    }

    private Container container(String position) {
        return (Container) Objects.requireNonNull(this.level.getBlockEntity(at(position)),
                () -> "no container at " + position);
    }

    private MobTurns mobs() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "v3 does not simulate the level").mobs();
    }

    private static BlockPos at(String position) {
        String[] coordinates = position.split(" ");
        return new BlockPos(Integer.parseInt(coordinates[0]), Integer.parseInt(coordinates[1]),
                Integer.parseInt(coordinates[2]));
    }
}
