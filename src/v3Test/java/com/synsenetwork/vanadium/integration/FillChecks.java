package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.fill.FillRequests;
import com.synsenetwork.vanadium.fill.FillRequestsAccess;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Large {@code /fill} commands that the console and players enter, through the same handlers as theirs. The blocks and
 * then their neighbours change over many ticks, while other commands and a connected player's break are done at once.
 * The results are compared with vanilla's own, which still runs the command in one piece for all others.
 *
 * <p>The game sprints meanwhile: a fill then gets one visit per tick, so a step always sees it under way.
 */
final class FillChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from every other chunk of the fixture. */
    private static final ChunkPos CHUNK = new ChunkPos(-181, -180);
    private static final int CHUNK_RADIUS = 3;
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** In blocks, in each direction. As much as vanilla allows by default, and 32 visits at least. */
    private static final int SIDE = 32;
    private static final int VOLUME = SIDE * SIDE * SIDE;

    /** In blocks above the ground. */
    private static final int HEIGHT = 10;

    /** In blocks between a box that is filled in visits and the same one for vanilla. */
    private static final int TWIN_OFFSET = 16;

    /** What follows the box in a command. One of them changes nothing. */
    private static final List<String> MODES = List.of("minecraft:oak_fence", "minecraft:oak_fence outline",
            "minecraft:glass hollow", "minecraft:oak_fence destroy", "minecraft:oak_fence strict",
            "minecraft:oak_fence keep", "minecraft:oak_fence replace minecraft:stone",
            "minecraft:air replace #minecraft:stairs destroy", "minecraft:dirt replace minecraft:bedrock",
            "minecraft:barrel[facing=up]{Items:[{Slot:0b,id:\"minecraft:diamond\",count:3}]}");

    /** A row of chunks, of which only the first and the last are loaded. */
    private static final ChunkPos ROW_START = new ChunkPos(-181, 200);
    private static final int ROW_CHUNKS = 9;
    private static final int ROW_HEIGHT = 8;

    private static final Identifier STORAGE = Identifier.withDefaultNamespace("fill_check_results");

    private static final int SPRINT_TICKS = 1_000_000;
    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Any sender's messages. */
    private static final class Replies implements CommandSource {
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

        /** All since the last call, each as its key and arguments. */
        List<String> take() {
            List<String> texts = new ArrayList<>();
            for (Component message : this.messages) {
                // A failure is the only sibling of an empty text.
                Component inner = message.getSiblings().isEmpty() ? message : message.getSiblings().getFirst();
                texts.add(inner.getContents() instanceof TranslatableContents contents
                        ? contents.getKey() + Arrays.toString(contents.getArgs()) : inner.getString());
            }
            this.messages.clear();
            return texts;
        }
    }

    private final DedicatedServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final FillRequests requests;
    private final BoundingBox box;
    private final BoundingBox modeBox;
    private final BoundingBox row;
    private final BlockPos first;
    private final BlockPos last;
    private final BlockPos firstLamp;
    private final BlockPos lastLamp;
    private final Replies replies = new Replies();
    private final CommandSourceStack console;

    /** What vanilla said to the same command. */
    private List<String> expected = List.of();

    /** From {@link #begin} on. */
    private ServerPlayer miner;
    private ServerPlayer watcher;

    /** Of the current try to break a block during a fill. */
    private BlockPos grass = BlockPos.ZERO;
    private int tries;
    private long mark;
    private int sequence;

    /** @param independence has the players */
    FillChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = (DedicatedServer) server;
        this.level = server.overworld();
        this.independence = independence;
        this.requests = ((FillRequestsAccess) server).vanadium$fillRequests();

        int y = this.level.getMinY() + GROUND_LAYERS + HEIGHT;
        this.first = CHUNK.getBlockAt(0, y, 0);
        this.last = this.first.offset(SIDE - 1, SIDE - 1, SIDE - 1);
        this.box = BoundingBox.fromCorners(this.first, this.last);
        this.firstLamp = this.first.west();
        this.lastLamp = this.last.east();
        // One block away from its twin on each side, as fences connect.
        this.modeBox = BoundingBox.fromCorners(this.first.offset(1, 1, 1), this.first.offset(14, 9, 10));
        this.row = BoundingBox.fromCorners(ROW_START.getBlockAt(0, y, 8),
                ROW_START.getBlockAt(ROW_CHUNKS * 16 - 1, y + ROW_HEIGHT - 1, 8));
        this.console = new CommandSourceStack(this.replies, Vec3.ZERO, Vec2.ZERO, this.level,
                LevelBasedPermissionSet.OWNER, Component.literal("Fill checks"), server);
    }

    void schedule(TickedChecks checks) {
        checks.then("fill: ask for the chunks", this::begin);
        checks.await("fill: they are there", LIMIT, () -> this.isLoaded(CHUNK, CHUNK_RADIUS));
        checks.then("fill: what vanilla refuses is refused at once", this::checkRefusals);

        this.scheduleStages(checks);
        this.scheduleOrder(checks);
        for (String mode : MODES) {
            checks.then("fill: " + mode + ", by vanilla and in visits", () -> this.beginMode(mode));
            checks.await("fill: " + mode + " ends as in vanilla", LIMIT, this::isModeDone);
        }
        checks.then("fill: whoever uses the result has it at once", this::checkObservedResults);
        this.scheduleBreak(checks);
        this.scheduleMissingChunks(checks);
        checks.then("fill: clear the chunks and let them go", this::end);
    }

    private void begin() {
        this.miner = this.player(this.independence.clients().getFirst());
        this.watcher = this.player(this.independence.clients().getLast());
        this.level.getChunkSource().addTicketWithRadius(TICKET, CHUNK, CHUNK_RADIUS);
        // From the next tick on.
        this.server.tickRateManager().requestGameToSprint(SPRINT_TICKS);
    }

    private ServerPlayer player(TestClient client) {
        int id = client.view().player();
        return this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
    }

    private boolean isLoaded(ChunkPos center, int radius) {
        for (int x = center.x() - radius; x <= center.x() + radius; x++) {
            for (int z = center.z() - radius; z <= center.z() + radius; z++) {
                if (this.level.getChunkSource().getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private void checkRefusals() {
        this.enter(command(BoundingBox.fromCorners(this.first, this.last.above()), "minecraft:stone"));
        this.checkReplies("a box above the limit", "commands.fill.toobig[32768, " + SIDE * SIDE * (SIDE + 1) + "]");

        check(!this.isLoaded(ROW_START, 0), "the row is loaded already");
        this.enter(command(this.row, "minecraft:stone"));
        this.checkReplies("a box in an unloaded chunk", "argument.pos.unloaded[]");

        // No operator yet.
        this.chat(this.miner, command(this.box, "minecraft:stone"));
        check(this.requests.size() == 0, "a refused command is under way");
        check(this.level.getBlockState(this.first).isAir(), "a refused command changed a block");
    }

    /** A redstone block only lights a lamp when it tells its neighbours, which none may do before all are placed. */
    private void scheduleStages(TickedChecks checks) {
        checks.then("fill: a player fills a box", () -> {
            this.level.setBlockAndUpdate(this.firstLamp, Blocks.REDSTONE_LAMP.defaultBlockState());
            this.level.setBlockAndUpdate(this.lastLamp, Blocks.REDSTONE_LAMP.defaultBlockState());
            this.server.getPlayerList().op(this.miner.nameAndId());
            this.server.getPlayerList().op(this.watcher.nameAndId());
            this.chat(this.miner, command(this.box, "minecraft:redstone_block"));
            check(this.requests.size() == 1, "the command is not under way");
            check(this.level.getBlockState(this.first).isAir(), "the command changed a block before its first visit");
        });
        checks.then("fill: a part is placed, and another player's command goes first", () -> {
            check(this.isAt(this.first, Blocks.REDSTONE_BLOCK), "no block was placed in a whole tick");
            check(this.level.getBlockState(this.last).isAir() && !this.isLit(this.firstLamp),
                    "the first tick placed all blocks");

            BlockPos elsewhere = this.first.offset(0, -2, 0);
            this.chat(this.watcher, "setblock " + text(elsewhere) + " minecraft:gold_block");
            check(this.isAt(elsewhere, Blocks.GOLD_BLOCK) && this.requests.size() == 1,
                    "a command waited for another player's fill");
            this.level.setBlockAndUpdate(elsewhere, Blocks.AIR.defaultBlockState());

            // The command was allowed when it was entered, so it goes on.
            this.server.getPlayerList().deop(this.miner.nameAndId());
            this.server.getPlayerList().deop(this.watcher.nameAndId());
        });
        checks.await("fill: the first neighbour hears once all blocks are placed", LIMIT, () -> {
            if (!this.isLit(this.firstLamp)) {
                return false;
            }
            this.checkBox(this.box, Blocks.REDSTONE_BLOCK);
            check(!this.isLit(this.lastLamp) && this.requests.size() == 1, "one tick told all neighbours");
            return true;
        });
        checks.await("fill: the last neighbour hears, too", LIMIT, () -> this.requests.size() == 0);
        checks.then("fill: its lamp is on", () -> check(this.isLit(this.lastLamp), "a neighbour heard nothing"));
    }

    /** The second box is so small that it would be done at once, if it weren't for the first. */
    private void scheduleOrder(TickedChecks checks) {
        BoundingBox inner = BoundingBox.fromCorners(this.last.offset(-3, -3, -3), this.last.offset(-1, -1, -1));
        checks.then("fill: two boxes, one in the other", () -> {
            this.replies.take();
            this.enter("/" + command(this.box, "minecraft:stone"));
            this.enter(command(inner, "minecraft:glass"));
            check(this.requests.size() == 2, "the second fill did not wait for the first");
        });
        checks.await("fill: both are done", LIMIT, () -> this.requests.size() == 0);
        checks.then("fill: the later one is on top, and both counts are right", () -> {
            this.checkReplies("two fills", "commands.fill.success[" + VOLUME + "]", "commands.fill.success[27]");
            for (BlockPos pos : positions(this.box)) {
                check(this.isAt(pos, inner.isInside(pos) ? Blocks.GLASS : Blocks.STONE),
                        () -> pos + " is " + this.level.getBlockState(pos));
            }
        });
    }

    private void beginMode(String mode) {
        this.vanilla(command(this.box, "minecraft:air"));
        BoundingBox twin = this.modeBox.moved(TWIN_OFFSET, 0, 0);
        List<Block> mixture = List.of(Blocks.AIR, Blocks.STONE, Blocks.AIR, Blocks.OAK_STAIRS, Blocks.AIR,
                Blocks.OAK_FENCE, Blocks.AIR, Blocks.CHEST, Blocks.AIR, Blocks.AIR, Blocks.DIRT);
        for (BoundingBox region : List.of(this.modeBox, twin)) {
            int index = 0;
            for (BlockPos pos : positions(region)) {
                // Not at each position, as every chest and block that is destroyed leaves items.
                Block block = index % 5 == 0 ? mixture.get(index / 5 % mixture.size()) : Blocks.AIR;
                this.level.setBlock(pos, block.defaultBlockState(), Block.UPDATE_ALL);
                if (this.level.getBlockEntity(pos) instanceof Container container) {
                    container.setItem(0, new ItemStack(Items.DIAMOND, 1 + index % 7));
                }
                index++;
            }
        }

        this.replies.take();
        this.vanilla(command(twin, mode));
        this.expected = this.replies.take();
        check(this.expected.size() == 1, () -> "vanilla said " + this.expected);
        this.enter(command(this.modeBox, mode));
        check(this.requests.size() == 1 && this.replies.take().isEmpty(), "the command is not under way");
    }

    private boolean isModeDone() {
        if (this.requests.size() > 0) {
            return false;
        }

        List<String> said = this.replies.take();
        check(said.equals(this.expected), () -> "said " + said + " instead of " + this.expected);
        for (BlockPos pos : positions(this.modeBox)) {
            BlockPos twin = pos.east(TWIN_OFFSET);
            BlockState state = this.level.getBlockState(pos);
            check(state.equals(this.level.getBlockState(twin)),
                    () -> pos + " is " + state + " instead of " + this.level.getBlockState(twin));
            check(Objects.equals(this.contents(pos), this.contents(twin)),
                    () -> "the block entity at " + pos + " is " + this.contents(pos)
                            + " instead of " + this.contents(twin));
        }

        Map<Item, Integer> dropped = this.takeDrops(this.modeBox);
        Map<Item, Integer> droppedByVanilla = this.takeDrops(this.modeBox.moved(TWIN_OFFSET, 0, 0));
        check(dropped.equals(droppedByVanilla), () -> "dropped " + dropped + " instead of " + droppedByVanilla);
        return true;
    }

    private @Nullable String contents(BlockPos pos) {
        BlockEntity entity = this.level.getBlockEntity(pos);
        return entity == null ? null : entity.saveWithoutMetadata(this.level.registryAccess()).toString();
    }

    private Map<Item, Integer> takeDrops(BoundingBox region) {
        Map<Item, Integer> items = new HashMap<>();
        for (ItemEntity entity : this.level.getEntitiesOfClass(ItemEntity.class, AABB.of(region))) {
            items.merge(entity.getItem().getItem(), entity.getItem().getCount(), Integer::sum);
            entity.discard();
        }
        return items;
    }

    /** {@code /execute store}, the next line of a function and a command block may never see half a fill. */
    private void checkObservedResults() {
        this.vanilla(command(this.box, "minecraft:air"));
        this.enter("execute store result storage " + STORAGE + " changed int 1 run "
                + command(this.box, "minecraft:stone"));
        this.checkDone(Blocks.STONE);
        int stored = this.server.getCommandStorage().get(STORAGE).getIntOr("changed", 0);
        check(stored == VOLUME, () -> "the stored result is " + stored);

        CommandFunction<CommandSourceStack> function = CommandFunction.fromLines(STORAGE,
                this.server.getFunctions().getDispatcher(), this.console,
                List.of(command(this.box, "minecraft:glass"), command(this.box, "minecraft:dirt")));
        this.server.getFunctions().execute(function, this.console);
        this.checkDone(Blocks.DIRT);

        BlockPos blockPos = this.first.below(2);
        this.level.setBlockAndUpdate(blockPos, Blocks.COMMAND_BLOCK.defaultBlockState());
        CommandBlockEntity entity = (CommandBlockEntity) Objects.requireNonNull(this.level.getBlockEntity(blockPos));
        BaseCommandBlock commandBlock = entity.getCommandBlock();
        commandBlock.setCommand(command(this.box, "minecraft:stone"));
        check(commandBlock.performCommand(this.level) && commandBlock.getSuccessCount() == 1,
                "the command block had no success");
        this.checkDone(Blocks.STONE);
        this.level.setBlockAndUpdate(blockPos, Blocks.AIR.defaultBlockState());
    }

    private void checkDone(Block block) {
        check(this.requests.size() == 0, "a fill whose result is used was put off");
        this.checkBox(this.box, block);
    }

    /**
     * The answer comes over TCP, for which the fill does not wait either. So a try can end before it, and is repeated
     * until the player was first.
     */
    private void scheduleBreak(TickedChecks checks) {
        checks.then("fill: a player breaks grass meanwhile", () -> {
            this.grass = this.placeForGrass();
            this.beginBreak();
        });
        checks.await("fill: the grass is broken before the fill is done", LIMIT, () -> {
            boolean answered = this.independence.clients().getFirst().view().find(this.mark,
                    ActionsAcknowledged.class, answer -> answer.sequence() >= this.sequence) != null;
            if (!answered) {
                return false;
            }

            check(this.level.getBlockState(this.grass).isAir(), "the break was acknowledged, but not done");
            if (this.requests.size() > 0) {
                return true;
            }
            this.tries++;
            check(this.tries < MAX_TRIES, "no break was answered before the fill was done");
            this.beginBreak();
            return false;
        });
        checks.await("fill: the fill is done as well", LIMIT, () -> this.requests.size() == 0);
        checks.then("fill: clear the drops", () -> this.takeDrops(new BoundingBox(this.grass).inflatedBy(3)));
    }

    private void beginBreak() {
        this.level.setBlockAndUpdate(this.grass, Blocks.SHORT_GRASS.defaultBlockState());
        TestClient client = this.independence.clients().getFirst();
        this.mark = client.view().mark();
        this.enter(command(this.box, this.tries % 2 == 0 ? "minecraft:glass" : "minecraft:stone"));
        check(this.requests.size() == 1, "the fill is not under way");
        this.sequence = client.startBreaking(this.grass, Direction.UP);
    }

    private BlockPos placeForGrass() {
        BlockPos feet = this.miner.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-2, -1, -2), feet.offset(2, 1, 2))) {
            if (this.level.getBlockState(pos).isAir() && this.isAt(pos.below(), Blocks.GRASS_BLOCK)
                    && !pos.equals(feet)) {
                return pos.immutable();
            }
        }
        throw new AssertionError("no place for grass near " + feet);
    }

    /** As in vanilla only the corners have to be loaded, but the server thread doesn't wait for the rest. */
    private void scheduleMissingChunks(TickedChecks checks) {
        ChunkPos end = new ChunkPos(ROW_START.x() + ROW_CHUNKS - 1, ROW_START.z());
        ChunkPos middle = new ChunkPos(ROW_START.x() + ROW_CHUNKS / 2, ROW_START.z());
        checks.then("fill: load both ends of a row", () -> {
            this.level.getChunkSource().addTicketWithRadius(TICKET, ROW_START, 0);
            this.level.getChunkSource().addTicketWithRadius(TICKET, end, 0);
        });
        checks.await("fill: they are loaded", LIMIT, () -> this.isLoaded(ROW_START, 0) && this.isLoaded(end, 0));
        checks.then("fill: fill the whole row", () -> {
            check(!this.isLoaded(middle, 0), "the middle is loaded already");
            this.replies.take();
            this.enter(command(this.row, "minecraft:stone"));
            check(this.requests.size() == 1 && !this.isLoaded(middle, 0),
                    "the server thread loaded the chunks in between");
        });
        checks.await("fill: the row is full", LIMIT, () -> this.requests.size() == 0);
        checks.then("fill: no block of it is missing", () -> {
            this.checkReplies("the row", "commands.fill.success[" + ROW_CHUNKS * 16 * ROW_HEIGHT + "]");
            this.level.getChunkSource().removeTicketWithRadius(TICKET, ROW_START, 0);
            this.level.getChunkSource().removeTicketWithRadius(TICKET, end, 0);
        });
    }

    private void end() {
        this.vanilla(command(this.box, "minecraft:air"));
        this.level.setBlockAndUpdate(this.firstLamp, Blocks.AIR.defaultBlockState());
        this.level.setBlockAndUpdate(this.lastLamp, Blocks.AIR.defaultBlockState());
        this.level.getChunkSource().removeTicketWithRadius(TICKET, CHUNK, CHUNK_RADIUS);
        this.server.tickRateManager().stopSprinting();
    }

    /** As if typed into the console. */
    private void enter(String command) {
        this.server.handleConsoleInput(command, this.console);
        this.server.handleConsoleInputs();
    }

    /** As if the client had sent it. */
    private void chat(ServerPlayer player, String command) {
        player.connection.handleChatCommand(new ServerboundChatCommandPacket(command));
    }

    /** Past the console and the chat, where vanilla does all of it at once. */
    private void vanilla(String command) {
        this.server.getCommands().performPrefixedCommand(this.console, command);
        check(this.requests.size() == 0, "a command of somebody else was put off");
    }

    private void checkReplies(String what, String... expected) {
        List<String> said = this.replies.take();
        check(said.equals(List.of(expected)), () -> what + ": the server said " + said);
    }

    private void checkBox(BoundingBox region, Block block) {
        for (BlockPos pos : positions(region)) {
            check(this.isAt(pos, block), () -> pos + " is " + this.level.getBlockState(pos));
        }
    }

    private boolean isAt(BlockPos pos, Block block) {
        return this.level.getBlockState(pos).is(block);
    }

    private boolean isLit(BlockPos lamp) {
        return this.level.getBlockState(lamp).getValue(RedstoneLampBlock.LIT);
    }

    private static Iterable<BlockPos> positions(BoundingBox region) {
        return BlockPos.betweenClosed(region.minX(), region.minY(), region.minZ(),
                region.maxX(), region.maxY(), region.maxZ());
    }

    private static String command(BoundingBox region, String rest) {
        return "fill " + region.minX() + " " + region.minY() + " " + region.minZ() + " "
                + region.maxX() + " " + region.maxY() + " " + region.maxZ() + " " + rest;
    }

    private static String text(BlockPos pos) {
        return pos.getX() + " " + pos.getY() + " " + pos.getZ();
    }
}
