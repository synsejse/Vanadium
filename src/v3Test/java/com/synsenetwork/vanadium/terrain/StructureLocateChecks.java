package com.synsenetwork.vanadium.terrain;

import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.locate.LocateRequests;
import com.synsenetwork.vanadium.locate.LocateRequestsAccess;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.TagType;
import net.minecraft.nbt.visitors.SkipAll;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.tags.StructureTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * {@code /locate structure}, entered into the console, finds what vanilla's search finds in new terrain of two
 * dimensions, also while the server is frozen and from the saved chunks afterwards. While one search waits for a region
 * file that is held, ticks go on and another search ends. No chunk stays loaded for a search that is over.
 *
 * <p>Vanilla's search runs on a thread of the checks with a structure manager of its own, which only that thread sees.
 * It creates the structures that it asks for in chunks that are in no level, so neither it nor its result needs the
 * server thread.
 */
final class StructureLocateChecks {
    /** Vanilla's for the command, in cells. */
    private static final int RADIUS = 100;

    /** In no other check's way. */
    private static final ChunkPos HELD_CHUNK = new ChunkPos(-5000, 5000);

    /** More than the steps take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 600;

    /** Vanilla's search reads the files one place after the other. */
    private static final Duration SEARCH_LIMIT = Duration.ofSeconds(300);
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration UNLOAD_LIMIT = Duration.ofSeconds(60);

    /** Before the levels close, which waits for the held file. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_structure_locate_checks", "release");

    /** @param argument as in the command */
    private record Target(String argument, HolderSet<Structure> structures) {
    }

    /** Keeps what the server says to whoever enters a command. Server thread. */
    private static final class Answers implements CommandSource {
        private final List<Component> messages = new ArrayList<>();

        @Override
        public void sendSystemMessage(Component message) {
            this.messages.add(message);
        }

        @Override
        public boolean acceptsSuccess() {
            return true;
        }

        @Override
        public boolean acceptsFailure() {
            return true;
        }

        @Override
        public boolean shouldInformAdmins() {
            return false;
        }

        /** All since the last call, as their keys and arguments. */
        private List<String> take() {
            List<String> texts = new ArrayList<>();
            for (Component message : this.messages) {
                // A failure is the only sibling of an empty text.
                Component inner = message.getSiblings().isEmpty() ? message : message.getSiblings().getFirst();
                texts.add(inner.getContents() instanceof TranslatableContents contents
                        ? text(contents.getKey(), contents.getArgs()) : inner.getString());
            }
            this.messages.clear();
            return texts;
        }

        private static String text(String key, Object... arguments) {
            StringBuilder text = new StringBuilder(key);
            for (Object argument : arguments) {
                text.append(' ').append(argument instanceof Component component ? component.getString() : argument);
            }
            return text.toString();
        }
    }

    /**
     * Lets vanilla's search ask for a chunk's structures without the chunk. Each search has its own. The server thread
     * makes it, and then only the thread of the search uses it.
     */
    private final class ChunklessStructures extends StructureManager {
        private final ServerLevel level;

        ChunklessStructures(ServerLevel level) {
            super(level, level.getServer().getWorldGenSettings().options(), freshCheck(level));
            this.level = level;
        }

        /** The level's own belongs to the server thread, and knows what our searches have loaded. */
        private static StructureCheck freshCheck(ServerLevel level) {
            ServerChunkCache chunks = level.getChunkSource();
            return new StructureCheck(chunks.chunkScanner(), level.registryAccess(),
                    level.getServer().getStructureTemplateManager(), level.dimension(), chunks.getGenerator(),
                    chunks.randomState(), level, chunks.getGenerator().getBiomeSource(), level.getSeed(),
                    level.getServer().getFixerUpper());
        }

        @Override
        public StructureCheckResult checkStructurePresence(ChunkPos pos, Structure structure,
                StructurePlacement placement, boolean createReference) {
            if (StructureLocateChecks.this.released) {
                throw new CancellationException("the checks are over");
            }

            StructureCheckResult known =
                    super.checkStructurePresence(pos, structure, placement, createReference);
            if (known != StructureCheckResult.CHUNK_LOAD_NEEDED) {
                return known;
            }

            ProtoChunk chunk = new ProtoChunk(pos, UpgradeData.EMPTY, this.level,
                    this.level.palettedContainerFactory(), null);
            ServerChunkCache chunks = this.level.getChunkSource();
            chunks.getGenerator().createStructures(this.level.registryAccess(), chunks.getGeneratorState(),
                    this, chunk, this.level.getServer().getStructureTemplateManager(),
                    this.level.dimension());
            StructureStart start = chunk.getStartForStructure(structure);
            return start != null && start.isValid() ? StructureCheckResult.START_PRESENT
                    : StructureCheckResult.START_NOT_PRESENT;
        }
    }

    /** Begins to look at a chunk, and then keeps its file until it is released. */
    private static final class HeldScan implements SkipAll {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public ValueResult visitRootEntry(TagType<?> type) {
            this.entered.countDown();
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held file was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held file was interrupted", e);
            }
            return ValueResult.HALT;
        }
    }

    /** One command and what vanilla finds for it. */
    private final class Search {
        private final ServerLevel level;
        private final Target target;
        private final Vec3 origin;
        private final Answers answers = new Answers();
        private @Nullable CompletableFuture<@Nullable Pair<BlockPos, Holder<Structure>>> vanilla;

        private Search(ServerLevel level, Target target, Vec3 origin) {
            this.level = level;
            this.target = target;
            this.origin = origin;
        }

        /** As if typed into the console. */
        private void enter() {
            int underWay = StructureLocateChecks.this.requests.size();
            MinecraftServer server = this.level.getServer();
            CommandSourceStack source = new CommandSourceStack(this.answers, this.origin, Vec2.ZERO, this.level,
                    LevelBasedPermissionSet.OWNER, Component.literal("Structure locate checks"), server);
            StructureLocateChecks.this.server.handleConsoleInput("locate structure " + this.target.argument, source);
            StructureLocateChecks.this.server.handleConsoleInputs();
            check(StructureLocateChecks.this.requests.size() == underWay + 1 && this.answers.messages.isEmpty(),
                    () -> this + " is not under way");
        }

        private void askVanilla() {
            StructureManager structures = new ChunklessStructures(this.level);
            this.vanilla = CompletableFuture.supplyAsync(
                    () -> WorkerBoundary.withStructures(structures, () -> this.findWith(structures)),
                    command -> Thread.ofPlatform().daemon().name("structure locate checks").start(command));
        }

        /** On the thread of vanilla's search. */
        private @Nullable Pair<BlockPos, Holder<Structure>> findWith(StructureManager structures) {
            // With the level's own it would race with the server thread, and could still find the same.
            check(this.level.structureManager() == structures, "vanilla's search would use the level's structures");
            return this.level.getChunkSource().getGenerator().findNearestMapStructure(this.level,
                    this.target.structures, BlockPos.containing(this.origin), RADIUS, false);
        }

        private boolean isVanillaDone() {
            return Objects.requireNonNull(this.vanilla, "vanilla was not asked").isDone();
        }

        private @Nullable BlockPos found() {
            Pair<BlockPos, Holder<Structure>> found =
                    Objects.requireNonNull(this.vanilla, "vanilla was not asked").join();
            return found == null ? null : found.getFirst();
        }

        private void checkAnswer() {
            Pair<BlockPos, Holder<Structure>> found =
                    Objects.requireNonNull(this.vanilla, "vanilla was not asked").join();
            List<String> said = this.answers.take();
            String expected = this.describe(found);
            check(said.equals(List.of(expected)), () -> this + " said " + said + " instead of " + expected);
        }

        /** In the words of {@code LocateCommand}. */
        private String describe(@Nullable Pair<BlockPos, Holder<Structure>> found) {
            if (found == null) {
                return Answers.text("commands.locate.structure.not_found", this.target.argument);
            }

            BlockPos pos = found.getFirst();
            BlockPos from = BlockPos.containing(this.origin);
            int distanceX = pos.getX() - from.getX();
            int distanceZ = pos.getZ() - from.getZ();
            String name = this.target.argument.startsWith("#")
                    ? this.target.argument + " (" + found.getSecond().getRegisteredName() + ")" : this.target.argument;
            return Answers.text("commands.locate.structure.success", name,
                    ComponentUtils.wrapInSquareBrackets(
                            Component.translatable("chat.coordinates", pos.getX(), "~", pos.getZ())),
                    Mth.floor(Mth.sqrt(distanceX * distanceX + distanceZ * distanceZ)));
        }

        @Override
        public String toString() {
            return "/locate structure " + this.target.argument + " from " + this.origin;
        }
    }

    private final DedicatedServer server;
    private final ServerLevel overworld;
    private final ServerLevel nether;
    private final LocateRequests requests;
    private final Registry<Structure> structures;

    /** Has a place in the file that is held. */
    private final RemoteChunk saved;
    private final HeldScan hold = new HeldScan();
    private @Nullable CompletableFuture<Void> flush;

    /** Done once the held file goes on. */
    private @Nullable CompletableFuture<Void> heldScan;
    private int heldTick;

    /** Ends a search of vanilla's that is under way. Written by the server thread. */
    private volatile boolean released;

    StructureLocateChecks(MinecraftServer server) {
        this.server = (DedicatedServer) server;
        this.overworld = server.overworld();
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the Nether");
        this.requests = ((LocateRequestsAccess) server).vanadium$locateRequests();
        this.structures = server.registryAccess().lookupOrThrow(Registries.STRUCTURE);
        this.saved = new RemoteChunk(this.overworld, HELD_CHUNK);
        ServerChunkEvents.CHUNK_UNLOAD.register((_, chunk) -> this.saved.noteUnload(chunk));
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
    }

    /** Lets everything go, also after a failure or if the server stops early. Calling it again does nothing. */
    void release() {
        this.released = true;
        this.hold.released.countDown();
        this.saved.removeTickets();
        this.server.tickRateManager().setFrozen(false);
    }

    void schedule(TickedChecks checks) {
        // In rings, from inside and from outside of the first one.
        this.scheduleComparison(checks, this.search(this.overworld, BuiltinStructures.STRONGHOLD, -3.5, 5.5));
        this.scheduleComparison(checks, this.search(this.overworld, StructureTags.EYE_OF_ENDER_LOCATED,
                -14_000.5, 9_000.5));
        // Several structures at the same places, and several grids.
        this.scheduleComparison(checks, this.search(this.overworld, StructureTags.MINESHAFT, 61_000.5, -47_000.5));
        this.scheduleComparison(checks, this.search(this.overworld, StructureTags.RUINED_PORTAL,
                -52_000.5, -52_000.5));
        // One with a chance for every chunk, one that keeps away from villages and one that is rare.
        this.scheduleComparison(checks, this.search(this.overworld, BuiltinStructures.BURIED_TREASURE,
                -90_000.5, 30_000.5));
        this.scheduleComparison(checks, this.search(this.overworld, BuiltinStructures.PILLAGER_OUTPOST,
                70_000.5, 70_000.5));
        this.scheduleComparison(checks, this.search(this.overworld, BuiltinStructures.WOODLAND_MANSION,
                -120_000.5, 110_000.5));
        this.scheduleComparison(checks, this.search(this.nether, BuiltinStructures.FORTRESS, -9_000.5, 12_000.5));
        this.scheduleComparison(checks, this.search(this.nether, BuiltinStructures.BASTION_REMNANT,
                15_000.5, -8_000.5));

        this.scheduleVillage(checks);
        this.scheduleHeldFile(checks);
    }

    private Search search(ServerLevel level, ResourceKey<Structure> structure, double x, double z) {
        return new Search(level, new Target(structure.identifier().toString(),
                HolderSet.direct(this.structures.getOrThrow(structure))), new Vec3(x, 70, z));
    }

    private Search search(ServerLevel level, TagKey<Structure> tag, double x, double z) {
        return new Search(level, new Target("#" + tag.location(), this.structures.getOrThrow(tag)),
                new Vec3(x, 70, z));
    }

    private void scheduleComparison(TickedChecks checks, Search search) {
        checks.then("structures: enter " + search, search::enter);
        checks.await("structures: it has ended", SEARCH_LIMIT, () -> this.requests.size() == 0);
        this.scheduleVanilla(checks, search);
    }

    private void scheduleVanilla(TickedChecks checks, Search search) {
        checks.then("structures: ask vanilla", search::askVanilla);
        checks.await("structures: vanilla has the same answer as " + search, SEARCH_LIMIT, () -> {
            if (!search.isVanillaDone()) {
                return false;
            }
            search.checkAnswer();
            return true;
        });
    }

    /** A frozen server still loads the chunk, and the second search has the answer of the first one in a file. */
    private void scheduleVillage(TickedChecks checks) {
        Search first = this.search(this.overworld, StructureTags.VILLAGE, -33_000.5, 81_000.5);
        checks.then("village: freeze the server", () -> this.server.tickRateManager().setFrozen(true));
        this.scheduleComparison(checks, first);
        checks.then("village: go on", () -> this.server.tickRateManager().setFrozen(false));
        checks.then("village: there is one", () -> check(first.found() != null, "there is no village to go on with"));
        checks.await("village: its chunk is let go", UNLOAD_LIMIT, () -> {
            ChunkPos village = ChunkPos.containing(Objects.requireNonNull(first.found()));
            return this.overworld.getChunkSource().chunkMap.getUpdatingChunkIfPresent(village.pack()) == null;
        });
        this.scheduleComparison(checks, this.search(this.overworld, StructureTags.VILLAGE, -33_000.5, 81_000.5));
    }

    /** Every chunk can have a treasure, so the held search begins with the chunk in the held file. */
    private void scheduleHeldFile(TickedChecks checks) {
        checks.then("held file: ask for a chunk", this.saved::askForFull);
        checks.await("held file: it is there", GENERATION_LIMIT, () -> this.saved.full() != null);
        checks.then("held file: let it go", this.saved::removeTickets);
        checks.await("held file: it is unloaded", UNLOAD_LIMIT, this.saved::isUnloaded);
        checks.then("held file: flush", () ->
                this.flush = this.overworld.getChunkSource().chunkMap.synchronize(true));
        checks.await("held file: it is written", UNLOAD_LIMIT, () -> hasSucceeded(this.flush));
        checks.then("held file: hold it", () ->
                this.heldScan = this.overworld.getChunkSource().chunkScanner().scanChunk(HELD_CHUNK, this.hold));
        checks.await("held file: it is held", UNLOAD_LIMIT, () -> {
            check(!hasSucceeded(this.heldScan), "the chunk is not in its file");
            return this.hold.entered.getCount() == 0;
        });

        Search held = this.search(this.overworld, BuiltinStructures.BURIED_TREASURE,
                HELD_CHUNK.getMinBlockX() + 8.5, HELD_CHUNK.getMinBlockZ() + 8.5);
        Search other = this.search(this.overworld, BuiltinStructures.STRONGHOLD, 11_000.5, -12_000.5);
        checks.then("held file: search in it", () -> {
            held.enter();
            this.heldTick = this.server.getTickCount();
        });
        checks.then("held file: search somewhere else", other::enter);
        checks.await("held file: the other search ends", SEARCH_LIMIT, () -> !other.answers.messages.isEmpty());
        checks.then("held file: the first one still waits, and the server doesn't", () -> {
            check(!hasSucceeded(this.heldScan), "the file was not held");
            check(this.requests.size() == 1 && held.answers.messages.isEmpty(), "the held search has ended");
            check(this.server.getTickCount() > this.heldTick, "no tick went by");
            this.hold.released.countDown();
        });
        checks.await("held file: it goes on", UNLOAD_LIMIT, () -> hasSucceeded(this.heldScan));
        checks.await("held file: the first one ends", SEARCH_LIMIT, () -> this.requests.size() == 0);
        this.scheduleVanilla(checks, other);
        this.scheduleVanilla(checks, held);
    }

    /** Whether the storage is done. Throws what it failed with. */
    private static boolean hasSucceeded(@Nullable CompletableFuture<Void> operation) {
        if (!Objects.requireNonNull(operation, "nothing was asked of the storage").isDone()) {
            return false;
        }
        operation.join();
        return true;
    }
}
