package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.removal.SavedScene;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.FillBiomeCommand;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Leaves the {@link SavedScene} in the world for {@code runRemoval}, which looks for it on a server without Vanadium:
 * a circuit at rest, ticks that are far away, a boat with riders, a claimed job site, light, a biome, a container in
 * the Nether, a player with a map, and a score. Here each of them only has to be there when its chunk or its player
 * goes. Nothing is cleaned up.
 */
final class RemovalStateChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    private static final ChunkPos CHUNK = new ChunkPos(SavedScene.CHUNK_X, SavedScene.CHUNK_Z);

    /** Loads only the chunk itself. Nothing in it ticks. */
    private static final TicketType NETHER_TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** In the chunk, and above the ground. */
    private static final Vec3 BOAT = new Vec3(12.5, 0, 9.5);
    private static final Vec3 VILLAGER = new Vec3(2.5, 0, 11.5);
    private static final Vec3 PLAYER = new Vec3(5.5, 0, 11.5);

    /** Only what this asks for happens to the block. Nothing around it hears of it. */
    private static final int QUIETLY = Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;

    private static final int MAP_SIDE = 128;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Terrain of the Nether is generated for the scene. */
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(90);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ServerLevel nether;

    /** On the ground, where the chunk begins. */
    private final BlockPos corner;

    private @Nullable Boat boat;
    private @Nullable Villager villager;
    private @Nullable TestClient client;

    RemovalStateChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the server has no Nether");
        this.corner = CHUNK.getBlockAt(0, this.level.getMinY() + GROUND_LAYERS, 0);

        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            if (this.client != null) {
                this.client.close();
            }
        });
    }

    /** Needs room for one player. The last checks of all, as what they leave has to be in the last save. */
    void schedule(TickedChecks checks) {
        checks.then("removal: load a chunk in two levels", () -> {
            // Not setChunkForced, which waits for the chunk.
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
            this.nether.getChunkSource().addTicketWithRadius(NETHER_TICKET, CHUNK, 0);
        });
        checks.await("removal: they are there", GENERATION_LIMIT, () -> this.level.isPositionEntityTicking(this.corner)
                && this.nether.getChunkSource().getChunkNow(CHUNK.x(), CHUNK.z()) != null);
        checks.then("removal: build a scene", () -> {
            check(at(SavedScene.LECTERN).getY() == this.corner.getY(), "the scene is not on the fixture's ground");
            this.buildGround();
            this.buildCircuit();
            this.buildLitRoom();
            this.buildPendingTicks();
            this.place(SavedScene.LECTERN, Blocks.LECTERN.defaultBlockState());
            this.fillDispenser();
            this.addBoat();
            this.noteScore();
        });
        checks.await("removal: the villager claims the job site", LIMIT, this::claimJobSite);
        checks.await("removal: the circuit is on and the room is lit", LIMIT, () -> this.isCircuitOn()
                && this.level.getBrightness(LightLayer.BLOCK, at(SavedScene.LIT_ROOM)) == SavedScene.ROOM_LIGHT);

        checks.then("removal: connect a player", () -> this.client = TestClient.connect(SavedScene.PLAYER,
                this.server.getPort(), this.server.registryAccess()));
        checks.await("removal: the player is in the game", LIMIT, this::isReady);
        checks.then("removal: equip the player and bring them to the scene", this::equipPlayer);
        checks.await("removal: the player is there", LIMIT, this::isReady);
        checks.then("removal: the player leaves", () -> Objects.requireNonNull(this.client).close());
        checks.await("removal: they are gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(SavedScene.PLAYER) == null);

        checks.then("removal: let the finished scene go", () -> {
            this.checkScene();
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
            this.nether.getChunkSource().removeTicketWithRadius(NETHER_TICKET, CHUNK, 0);
        });
    }

    /** Grass would turn into dirt below the blocks at some time, and tell them so. */
    private void buildGround() {
        for (BlockPos pos : BlockPos.betweenClosed(this.corner.below(), this.corner.offset(15, -1, 15))) {
            this.level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
        }

        ResourceKey<Biome> biome =
                ResourceKey.create(Registries.BIOME, Identifier.parse(SavedScene.BIOME));
        check(FillBiomeCommand.fill(this.level, this.corner.atY(this.level.getMinY()), this.corner.offset(15, 15, 15),
                this.level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(biome)).left().isPresent(),
                "the biome was not changed");
    }

    private void buildCircuit() {
        BlockPos lever = at(SavedScene.LEVER);
        this.place(SavedScene.LEVER, Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR));
        for (BlockPos wire : BlockPos.betweenClosed(at(SavedScene.FIRST_WIRE), at(SavedScene.LAST_WIRE))) {
            this.level.setBlockAndUpdate(wire, Blocks.REDSTONE_WIRE.defaultBlockState());
        }
        this.place(SavedScene.CIRCUIT_LAMP, Blocks.REDSTONE_LAMP.defaultBlockState());
        ((LeverBlock) Blocks.LEVER).pull(this.level.getBlockState(lever), this.level, lever, null);
    }

    private void buildLitRoom() {
        for (BlockPos pos : BlockPos.betweenClosed(at(SavedScene.GLOWSTONE).offset(-1, -1, -1),
                at(SavedScene.LIT_ROOM).offset(1, 1, 1))) {
            this.level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
        }
        this.place(SavedScene.LIT_ROOM, Blocks.AIR.defaultBlockState());
        this.place(SavedScene.GLOWSTONE, Blocks.GLOWSTONE.defaultBlockState());
    }

    /** Each tick changes something, and nothing else would. A second tick of the same block doesn't count. */
    private void buildPendingTicks() {
        BlockPos lamp = at(SavedScene.LAMP);
        this.level.setBlock(lamp, Blocks.REDSTONE_LAMP.defaultBlockState().setValue(RedstoneLampBlock.LIT, true),
                QUIETLY);
        this.level.scheduleTick(lamp, Blocks.REDSTONE_LAMP, SavedScene.TICK_DELAY);

        BlockPos spring = at(SavedScene.SPRING);
        for (BlockPos pos : BlockPos.betweenClosed(spring.offset(-1, -2, -1), spring.offset(1, 1, 1))) {
            this.level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
        }
        this.place(SavedScene.BELOW_SPRING, Blocks.AIR.defaultBlockState());
        this.level.setBlock(spring, Blocks.WATER.defaultBlockState(), QUIETLY);
        this.level.scheduleTick(spring, Fluids.WATER, SavedScene.TICK_DELAY);
    }

    private void fillDispenser() {
        BlockPos pos = at(SavedScene.DISPENSER);
        this.nether.setBlock(pos, Blocks.DISPENSER.defaultBlockState(), QUIETLY);
        DispenserBlockEntity dispenser = (DispenserBlockEntity) Objects.requireNonNull(
                this.nether.getBlockEntity(pos), "the dispenser has no contents");
        dispenser.setItem(SavedScene.DISPENSER_SLOT, new ItemStack(Items.DIAMOND, SavedScene.DIAMONDS));
    }

    /** Neither a cow nor a pig: the removal checks look for those of other checks by their type. */
    private void addBoat() {
        this.boat = this.add(EntityTypes.OAK_BOAT, BOAT);
        this.boat.addTag(SavedScene.BOAT_TAG);

        Sheep sheep = this.add(EntityTypes.SHEEP, BOAT);
        sheep.setColor(DyeColor.RED);
        sheep.setHealth(SavedScene.SHEEP_HEALTH);
        Chicken chicken = this.add(EntityTypes.CHICKEN, BOAT);
        check(sheep.startRiding(this.boat) && chicken.startRiding(this.boat), "a rider did not get on");
    }

    private void noteScore() {
        Objective objective = this.server.getScoreboard().addObjective(SavedScene.OBJECTIVE, ObjectiveCriteria.DUMMY,
                Component.literal(SavedScene.OBJECTIVE), ObjectiveCriteria.RenderType.INTEGER, false, null);
        this.server.getScoreboard().getOrCreatePlayerScore(ScoreHolder.forNameOnly(SavedScene.SCORE_HOLDER), objective)
                .set(SavedScene.SCORE);

        CompoundTag stored = new CompoundTag();
        stored.putInt(SavedScene.STORAGE_KEY, SavedScene.STORED);
        this.server.getCommandStorage().set(Identifier.parse(SavedScene.STORAGE), stored);
    }

    /** As vanilla does once a villager has reached it. False until the lectern has its record. */
    private boolean claimJobSite() {
        BlockPos lectern = at(SavedScene.LECTERN);
        if (this.level.getPoiManager().take(type -> type.is(PoiTypes.LIBRARIAN), (_, pos) -> pos.equals(lectern),
                lectern, 1).isEmpty()) {
            return false;
        }

        // It doesn't think, so it can't lose its job site either.
        this.villager = this.add(EntityTypes.VILLAGER, VILLAGER);
        this.villager.setNoAi(true);
        this.villager.addTag(SavedScene.VILLAGER_TAG);
        this.villager.setVillagerData(this.villager.getVillagerData()
                .withProfession(this.level.registryAccess(), VillagerProfession.LIBRARIAN));
        this.villager.getBrain().setMemory(MemoryModuleType.JOB_SITE, GlobalPos.of(this.level.dimension(), lectern));
        return true;
    }

    /** Something for each of the player's three files. */
    private void equipPlayer() {
        ServerPlayer player = this.player();
        player.experienceLevel = SavedScene.LEVEL;
        player.getStats().setValue(player, Stats.CUSTOM.get(Stats.JUMP), SavedScene.JUMPS);
        AdvancementHolder advancement = Objects.requireNonNull(
                this.server.getAdvancements().get(Identifier.parse(SavedScene.ADVANCEMENT)), "no such advancement");
        player.getAdvancements().award(advancement, SavedScene.CRITERION);

        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.setDamageValue(SavedScene.SWORD_DAMAGE);
        sword.set(DataComponents.CUSTOM_NAME, Component.literal(SavedScene.SWORD_NAME));
        player.getInventory().setItem(SavedScene.SWORD_SLOT, sword);
        player.getInventory().setItem(Inventory.getSelectionSize() + SavedScene.MAP_SLOT, this.createMap());
        player.getEnderChestInventory().setItem(SavedScene.EMERALD_SLOT,
                new ItemStack(Items.EMERALD, SavedScene.EMERALDS));
        player.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.GOLDEN_HELMET));

        Vec3 place = this.inChunk(PLAYER);
        check(player.teleportTo(this.level, place.x, place.y, place.z, Set.of(), 0, 0, false),
                "the player was not placed");
    }

    /** Locked, so that nobody who holds it draws on it. */
    private ItemStack createMap() {
        ItemStack map = MapItem.create(this.level, this.corner.getX(), this.corner.getZ(), (byte) 0, false, false);
        MapId id = Objects.requireNonNull(map.get(DataComponents.MAP_ID), "the map has no number");
        MapItemSavedData picture = Objects.requireNonNull(this.level.getMapData(id), "the map has no picture");
        picture.setColor(SavedScene.MAP_PIXEL % MAP_SIDE, SavedScene.MAP_PIXEL / MAP_SIDE,
                (byte) SavedScene.MAP_COLOR);
        this.level.setMapData(id, picture.locked());
        return map;
    }

    /** What is saved from here on is what the other server has to find. */
    private void checkScene() {
        BlockPos lamp = at(SavedScene.LAMP);
        BlockPos spring = at(SavedScene.SPRING);
        check(this.level.getBlockState(lamp).getValue(RedstoneLampBlock.LIT)
                && this.level.getBlockTicks().hasScheduledTick(lamp, Blocks.REDSTONE_LAMP),
                "the lamp's tick did not wait");
        check(this.level.getBlockState(at(SavedScene.BELOW_SPRING)).isAir()
                && this.level.getFluidTicks().hasScheduledTick(spring, Fluids.WATER), "the water did not wait");
        check(this.isCircuitOn(), "the circuit did not stay on");

        check(Objects.requireNonNull(this.boat).isAlive() && this.boat.getPassengers().size() == 2,
                "the boat has lost a rider");
        check(Objects.requireNonNull(this.villager).isAlive(), "the villager is gone");
    }

    private boolean isCircuitOn() {
        return this.power(SavedScene.FIRST_WIRE) == SavedScene.FIRST_POWER
                && this.power(SavedScene.LAST_WIRE) == SavedScene.LAST_POWER
                && this.level.getBlockState(at(SavedScene.CIRCUIT_LAMP)).getValue(RedstoneLampBlock.LIT);
    }

    private int power(String wire) {
        return this.level.getBlockState(at(wire)).getValue(RedstoneWireBlock.POWER);
    }

    /** Whether the client has its chunks and is where the server has the player. */
    private boolean isReady() {
        ClientView view = Objects.requireNonNull(this.client, "nobody has connected").view();
        view.checkConnected();
        ServerPlayer player = this.server.getPlayerList().getPlayerByName(SavedScene.PLAYER);
        return player != null && view.status() == ClientView.Status.READY
                && view.placement().position().equals(player.position());
    }

    private ServerPlayer player() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(SavedScene.PLAYER),
                "the player is missing");
    }

    private <T extends Entity> T add(EntityType<T> type, Vec3 place) {
        T entity = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
        entity.snapTo(this.inChunk(place), 0, 0);
        check(this.level.addFreshEntity(entity), () -> entity + " was not added");
        return entity;
    }

    private void place(String position, BlockState state) {
        check(this.level.setBlockAndUpdate(at(position), state), () -> "nothing was placed at " + position);
    }

    private Vec3 inChunk(Vec3 place) {
        return place.add(Vec3.atLowerCornerOf(this.corner));
    }

    private static BlockPos at(String position) {
        String[] coordinates = position.split(" ");
        return new BlockPos(Integer.parseInt(coordinates[0]), Integer.parseInt(coordinates[1]),
                Integer.parseInt(coordinates[2]));
    }
}
