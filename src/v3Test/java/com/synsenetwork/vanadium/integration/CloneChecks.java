package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.clone.CloneRequests;
import com.synsenetwork.vanadium.clone.CloneRequestsAccess;
import com.synsenetwork.vanadium.fill.FillRequests;
import com.synsenetwork.vanadium.fill.FillRequestsAccess;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Large {@code /clone} commands that the console and players enter, through the same handlers as theirs. Blocks, block
 * entities, points of interest and scheduled ticks are compared with what vanilla's own command makes of the same
 * source. Edits of both boxes during a clone may neither lose nor double what is in a chest.
 *
 * <p>The game sprints meanwhile: a clone then gets one visit per tick, so a step always sees it under way.
 */
final class CloneChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from every other chunk of the fixture. */
    private static final ChunkPos CHUNK = new ChunkPos(-181, -230);
    private static final int CHUNK_RADIUS = 3;

    /** Nothing in these chunks ticks, so copies stay as they were placed. */
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** In blocks, in each direction. As much as vanilla allows by default, and 32 visits at least in each phase. */
    private static final int SIDE = 32;
    private static final int VOLUME = SIDE * SIDE * SIDE;

    /** In blocks above the ground, which is below zero. */
    private static final int HEIGHT = 10;

    /** In blocks along x, from a source to its destination. */
    private static final int OFFSET = 35;

    /** In blocks along z, from a copy that is made in visits to vanilla's. */
    private static final int TWIN_OFFSET = 16;

    /** What follows the destination in a command. One of them changes nothing. */
    private static final List<String> MODES = List.of("", " replace force", " masked", " strict", " strict masked",
            " filtered minecraft:stone", " filtered #minecraft:stairs normal",
            " filtered minecraft:chest{Items:[{id:\"minecraft:diamond\"}]}", " filtered minecraft:bedrock");

    /** Where the mixture of blocks begins, in blocks above the ones that are placed one by one. */
    private static final int MIXTURE_HEIGHT = 3;
    private static final int BUTTON_DELAY = 1_000;

    private static final Identifier STORAGE = Identifier.withDefaultNamespace("clone_check_results");

    private static final int SPRINT_TICKS = 1_000_000;
    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final DedicatedServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final CloneRequests requests;
    private final FillRequests fills;
    private final BoundingBox source;
    private final BoundingBox destination;
    private final BoundingBox modeSource;
    private final BoundingBox modeCopy;
    private final BoundingBox modeTwin;
    private final BlockPos first;
    private final BlockPos last;
    private final Replies replies = new Replies();
    private final CommandSourceStack console;

    /** What vanilla said to the same command. */
    private List<String> expected = List.of();

    /** From {@link #begin} on. */
    private ServerPlayer builder;
    private ServerPlayer watcher;

    /** Of the current try to break a block during a clone. */
    private BlockPos grass = BlockPos.ZERO;
    private int tries;
    private long mark;
    private int sequence;

    /** @param independence has the players */
    CloneChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = (DedicatedServer) server;
        this.level = server.overworld();
        this.independence = independence;
        this.requests = ((CloneRequestsAccess) server).vanadium$cloneRequests();
        this.fills = ((FillRequestsAccess) server).vanadium$fillRequests();

        int y = this.level.getMinY() + GROUND_LAYERS + HEIGHT;
        this.first = CHUNK.getBlockAt(0, y, 0).west(OFFSET - 1);
        this.last = this.first.offset(SIDE - 1, SIDE - 1, SIDE - 1);
        this.source = BoundingBox.fromCorners(this.first, this.last);
        this.destination = this.source.moved(OFFSET, 0, 0);
        this.modeSource = BoundingBox.fromCorners(this.first.offset(1, 1, 1), this.first.offset(14, 9, 10));
        this.modeCopy = this.modeSource.moved(OFFSET, 0, 0);
        this.modeTwin = this.modeCopy.moved(0, 0, TWIN_OFFSET);
        this.console = new CommandSourceStack(this.replies, Vec3.ZERO, Vec2.ZERO, this.level,
                LevelBasedPermissionSet.OWNER, Component.literal("Clone checks"), server);
    }

    void schedule(TickedChecks checks) {
        checks.then("clone: ask for the chunks", this::begin);
        checks.await("clone: they are there", LIMIT, this::isLoaded);
        checks.then("clone: what vanilla refuses is refused at once", this::checkRefusals);

        for (String mode : MODES) {
            checks.then("clone:" + mode + ", by vanilla and in visits", () -> this.beginMode(mode));
            checks.await("clone:" + mode + " ends as in vanilla", LIMIT, () -> this.isModeDone(mode));
        }
        this.scheduleEdits(checks);
        this.scheduleOrder(checks);
        this.scheduleOppositeOrder(checks);
        this.scheduleBusyBoxes(checks);
        checks.then("clone: move and overlapping boxes are done in one piece", this::checkWholeModes);
        checks.then("clone: whoever uses the result has it at once", this::checkObservedResults);
        this.scheduleBreak(checks);
        checks.then("clone: clear the chunks and let them go", this::end);
    }

    private void begin() {
        this.builder = this.player(this.independence.clients().getFirst());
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

    private boolean isLoaded() {
        for (int x = CHUNK.x() - CHUNK_RADIUS; x <= CHUNK.x() + CHUNK_RADIUS; x++) {
            for (int z = CHUNK.z() - CHUNK_RADIUS; z <= CHUNK.z() + CHUNK_RADIUS; z++) {
                if (this.level.getChunkSource().getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private void checkRefusals() {
        check(this.source.maxX() < 0 && this.source.maxY() < 0 && this.source.maxZ() < 0,
                "the source is not at negative coordinates");

        this.enter(command(this.source, this.first.east(), ""));
        this.checkReplies("boxes that overlap", "commands.clone.overlap[]");

        BoundingBox tooLarge = BoundingBox.fromCorners(this.first, this.last.above());
        this.enter(command(tooLarge, this.copyOf(this.first), ""));
        this.checkReplies("a box above the limit",
                "commands.clone.toobig[32768, " + SIDE * SIDE * (SIDE + 1) + "]");

        this.enter(command(this.source, this.first.east(10_000), ""));
        this.checkReplies("an unloaded destination", "argument.pos.unloaded[]");

        // No operator yet.
        this.chat(this.builder, command(this.source, this.copyOf(this.first), ""));
        check(this.requests.size() == 0, "a refused command is under way");
    }

    private void beginMode(String mode) {
        this.vanilla(fill(this.source, "minecraft:air"));
        this.vanilla(fill(this.destination, "minecraft:air"));
        this.buildSource();
        this.buildOldBlocks(this.modeCopy);
        this.buildOldBlocks(this.modeTwin);
        this.takeDrops(this.destination);

        this.replies.take();
        this.vanilla(command(this.modeSource, corner(this.modeTwin), mode));
        this.expected = this.replies.take();
        check(this.expected.size() == 1, () -> "vanilla said " + this.expected);
        this.enter(command(this.modeSource, corner(this.modeCopy), mode));
        check(this.requests.size() == 1 && this.replies.take().isEmpty(), "the command is not under way");
    }

    /** Some blocks whose state, contents or ticks are easily lost, and above them a mixture. */
    private void buildSource() {
        BlockPos corner = corner(this.modeSource);

        // Pressed, and due to come out by a scheduled tick only.
        this.level.setBlockAndUpdate(corner, Blocks.STONE.defaultBlockState());
        this.level.setBlockAndUpdate(corner.above(), Blocks.STONE_BUTTON.defaultBlockState()
                .setValue(ButtonBlock.FACE, AttachFace.FLOOR).setValue(ButtonBlock.POWERED, true));
        this.level.scheduleTick(corner.above(), Blocks.STONE_BUTTON, BUTTON_DELAY);

        // Never opened, so nobody knows what is in it.
        BlockPos barrel = corner.offset(3, 0, 0);
        this.level.setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
        ((RandomizableContainer) Objects.requireNonNull(this.level.getBlockEntity(barrel)))
                .setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 42L);

        BlockState chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        BlockPos left = corner.offset(5, 0, 0);
        this.setExactly(left, chest.setValue(ChestBlock.TYPE, ChestType.LEFT));
        this.setExactly(left.east(), chest.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        this.container(left).setItem(1, new ItemStack(Items.DIAMOND, 11));
        this.container(left.east()).setItem(2, new ItemStack(Items.EMERALD, 12));

        // A point of interest.
        this.level.setBlockAndUpdate(corner.offset(9, 0, 0), Blocks.LECTERN.defaultBlockState());
        check(this.level.getPoiManager().getType(corner.offset(9, 0, 0)).isPresent(), "the lectern is no work place");

        this.setExactly(corner.offset(11, 0, 0),
                Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.ENABLED, false));
        // Without the block that it would need.
        this.setExactly(corner.offset(0, 1, 4), Blocks.TORCH.defaultBlockState());

        List<Block> mixture = List.of(Blocks.STONE, Blocks.OAK_STAIRS, Blocks.OAK_FENCE, Blocks.CHEST, Blocks.DIRT,
                Blocks.SAND, Blocks.OAK_FENCE);
        int index = 0;
        for (BlockPos pos : positions(BoundingBox.fromCorners(corner.above(MIXTURE_HEIGHT), new BlockPos(
                this.modeSource.maxX(), this.modeSource.maxY(), this.modeSource.maxZ())))) {
            if (index % 3 == 0) {
                this.level.setBlockAndUpdate(pos, mixture.get(index / 3 % mixture.size()).defaultBlockState());
                if (this.level.getBlockEntity(pos) instanceof Container container) {
                    container.setItem(0, new ItemStack(Items.DIAMOND, 1 + index % 7));
                }
            }
            index++;
        }
    }

    /** What a clone replaces, without dropping any of it. */
    private void buildOldBlocks(BoundingBox region) {
        int index = 0;
        for (BlockPos pos : positions(region)) {
            if (index % 7 == 0) {
                this.level.setBlockAndUpdate(pos, Blocks.CHEST.defaultBlockState());
                this.container(pos).setItem(0, new ItemStack(Items.GOLD_INGOT, 1 + index % 5));
            } else if (index % 7 == 3) {
                this.level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
            }
            index++;
        }
        BlockPos support = corner(region).offset(2, 0, 7);
        this.level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        this.level.setBlockAndUpdate(support.above(), Blocks.TORCH.defaultBlockState());
    }

    private void setExactly(BlockPos pos, BlockState state) {
        this.level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
    }

    private boolean isModeDone(String mode) {
        if (this.requests.size() > 0) {
            return false;
        }

        List<String> said = this.replies.take();
        check(said.equals(this.expected), () -> "said " + said + " instead of " + this.expected);
        for (BlockPos pos : positions(this.modeCopy)) {
            BlockPos twin = pos.south(TWIN_OFFSET);
            BlockState state = this.level.getBlockState(pos);
            check(state.equals(this.level.getBlockState(twin)),
                    () -> pos + " is " + state + " instead of " + this.level.getBlockState(twin));
            check(Objects.equals(this.contents(pos), this.contents(twin)),
                    () -> "the block entity at " + pos + " is " + this.contents(pos)
                            + " instead of " + this.contents(twin));
            check(this.level.getPoiManager().getType(pos).equals(this.level.getPoiManager().getType(twin)),
                    () -> "the point of interest at " + pos + " differs");
            check(this.level.getBlockTicks().hasScheduledTick(pos, state.getBlock())
                            == this.level.getBlockTicks().hasScheduledTick(twin, state.getBlock()),
                    () -> "the scheduled tick of " + state + " at " + pos + " differs");
        }

        Map<Item, Integer> dropped = this.takeDrops(this.modeCopy);
        Map<Item, Integer> droppedByVanilla = this.takeDrops(this.modeTwin);
        check(dropped.equals(droppedByVanilla), () -> "dropped " + dropped + " instead of " + droppedByVanilla);
        if (mode.isEmpty()) {
            this.checkWholeCopy(dropped);
        }
        return true;
    }

    /** That the comparison has something to compare. */
    private void checkWholeCopy(Map<Item, Integer> dropped) {
        check(dropped.isEmpty(), () -> "the replaced blocks dropped " + dropped);
        BlockPos corner = corner(this.modeCopy);
        check(this.level.getBlockTicks().hasScheduledTick(corner.above(), Blocks.STONE_BUTTON),
                "the pressed button would never come out");
        check(this.container(corner.offset(5, 0, 0)).getItem(1).getCount() == 11
                && this.container(corner.offset(6, 0, 0)).getItem(2).getCount() == 12, "the double chest lost items");
        check(String.valueOf(this.contents(corner.offset(3, 0, 0))).contains("LootTable"),
                "the barrel lost its loot table");
        check(this.level.getPoiManager().getType(corner.offset(9, 0, 0)).isPresent(), "the lectern is no work place");
    }

    private @Nullable String contents(BlockPos pos) {
        BlockEntity entity = this.level.getBlockEntity(pos);
        return entity == null ? null : entity.saveWithoutMetadata(this.level.registryAccess()).toString();
    }

    private Container container(BlockPos pos) {
        return (Container) Objects.requireNonNull(this.level.getBlockEntity(pos), () -> "no container at " + pos);
    }

    private Map<Item, Integer> takeDrops(BoundingBox region) {
        Map<Item, Integer> items = new HashMap<>();
        for (ItemEntity entity : this.level.getEntitiesOfClass(ItemEntity.class, AABB.of(region))) {
            items.merge(entity.getItem().getItem(), entity.getItem().getCount(), Integer::sum);
            entity.discard();
        }
        return items;
    }

    /** Chests are placed after all full blocks, so both are still to come when the first stone is there. */
    private void scheduleEdits(TickedChecks checks) {
        BlockPos chest = this.first;
        BlockPos otherChest = this.last;
        BlockPos firstStone = this.first.east();
        BlockPos lastStone = this.last.west();
        checks.then("clone: a player copies a box with two chests", () -> {
            this.vanilla(fill(this.source, "minecraft:stone"));
            this.vanilla(fill(this.destination, "minecraft:air"));
            this.level.setBlockAndUpdate(chest, Blocks.CHEST.defaultBlockState());
            this.level.setBlockAndUpdate(otherChest, Blocks.CHEST.defaultBlockState());
            this.container(chest).setItem(0, new ItemStack(Items.DIAMOND, 5));
            this.takeDrops(this.destination);

            this.server.getPlayerList().op(this.builder.nameAndId());
            this.server.getPlayerList().op(this.watcher.nameAndId());
            this.chat(this.builder, command(this.source, this.copyOf(this.first), ""));
            check(this.requests.size() == 1, "the command is not under way");
            check(this.level.getBlockState(this.copyOf(firstStone)).isAir(),
                    "the command changed a block before its first visit");
        });
        checks.await("clone: the first blocks are placed", LIMIT,
                () -> this.isAt(this.copyOf(firstStone), Blocks.STONE));
        checks.then("clone: both boxes are edited, and another player's command goes first", () -> {
            check(this.requests.size() == 1 && this.level.getBlockState(this.copyOf(lastStone)).isAir(),
                    "one visit placed all blocks");
            this.container(otherChest).setItem(0, this.container(chest).removeItemNoUpdate(0));
            this.level.setBlockAndUpdate(lastStone, Blocks.GOLD_BLOCK.defaultBlockState());
            this.level.setBlockAndUpdate(this.copyOf(chest), Blocks.CHEST.defaultBlockState());
            this.container(this.copyOf(chest)).setItem(3, new ItemStack(Items.EMERALD, 9));

            this.chat(this.watcher, "setblock " + text(this.copyOf(firstStone)) + " minecraft:gold_block");
            check(this.isAt(this.copyOf(firstStone), Blocks.GOLD_BLOCK) && this.requests.size() == 1,
                    "a command waited for another player's clone");

            // The command was allowed when it was entered, so it goes on.
            this.server.getPlayerList().deop(this.builder.nameAndId());
            this.server.getPlayerList().deop(this.watcher.nameAndId());
        });
        checks.await("clone: it is done", LIMIT, () -> this.requests.size() == 0);
        checks.then("clone: the copy is the source as it was, and the later edits stay", () -> {
            check(this.count(chest) == 0 && this.count(otherChest) == 5, "the clone changed its source");
            check(this.count(this.copyOf(chest)) == 5 && this.count(this.copyOf(otherChest)) == 0,
                    "what moved between the chests is missing or there twice");
            check(this.container(this.copyOf(chest)).getItem(3).isEmpty(), "the old chest was not replaced");
            check(this.isAt(this.copyOf(lastStone), Blocks.STONE), "a later edit of the source was copied");
            check(this.isAt(this.copyOf(firstStone), Blocks.GOLD_BLOCK), "an edit of a placed block was undone");
            Map<Item, Integer> dropped = this.takeDrops(this.destination);
            check(dropped.isEmpty(), () -> "the clone dropped " + dropped);
        });
    }

    /** How many items are in the first slot. */
    private int count(BlockPos chest) {
        return this.container(chest).getItem(0).getCount();
    }

    /** The last box is so small that it would be done at once, if it weren't for the others. */
    private void scheduleOrder(TickedChecks checks) {
        BoundingBox part = BoundingBox.fromCorners(this.copyOf(this.last).offset(-3, -3, -3),
                this.copyOf(this.last));
        BoundingBox partCopy = part.moved(0, 6, 0);
        checks.then("clone: a fill, a clone of it and a clone of that", () -> {
            this.vanilla(fill(this.destination, "minecraft:air"));
            this.replies.take();
            this.enter("/" + fill(this.source, "minecraft:glass"));
            this.enter("/" + command(this.source, this.copyOf(this.first), ""));
            this.enter(command(part, corner(partCopy), ""));
            check(this.fills.size() == 1 && this.requests.size() == 2, "the clones did not wait");
        });
        checks.await("clone: all are done", LIMIT, () -> this.fills.size() == 0 && this.requests.size() == 0);
        checks.then("clone: each has copied the one before", () -> {
            this.checkReplies("a fill and two clones", "commands.fill.success[" + VOLUME + "]",
                    "commands.clone.success[" + VOLUME + "]", "commands.clone.success[64]");
            this.checkBox(this.destination, Blocks.GLASS);
            this.checkBox(partCopy, Blocks.GLASS);
            this.vanilla(fill(partCopy, "minecraft:air"));
        });
    }

    /** Fills of both boxes of an earlier clone, of which the second is small enough to be done at once. */
    private void scheduleOppositeOrder(TickedChecks checks) {
        BoundingBox part = BoundingBox.fromCorners(this.copyOf(this.first), this.copyOf(this.first).offset(3, 3, 3));
        checks.then("clone: a clone, and fills of what it copies and places", () -> {
            this.vanilla(fill(this.source, "minecraft:stone"));
            this.vanilla(fill(this.destination, "minecraft:air"));
            this.replies.take();
            this.enter(command(this.source, this.copyOf(this.first), ""));
            this.enter(fill(this.source, "minecraft:dirt"));
            this.enter(fill(part, "minecraft:glass"));
            check(this.requests.size() == 1 && this.fills.size() == 2, "the fills did not wait");
        });
        checks.await("clone: the clone and both fills are done", LIMIT,
                () -> this.fills.size() == 0 && this.requests.size() == 0);
        checks.then("clone: neither fill went in front of it", () -> {
            // The fill of the source can end before the clone, which has its copy by then.
            List<String> said = this.replies.take();
            check(said.size() == 3 && Set.copyOf(said).equals(Set.of("commands.clone.success[" + VOLUME + "]",
                    "commands.fill.success[" + VOLUME + "]", "commands.fill.success[64]")), () -> "said " + said);
            this.checkBox(this.source, Blocks.DIRT);
            for (BlockPos pos : positions(this.destination)) {
                check(this.isAt(pos, part.isInside(pos) ? Blocks.GLASS : Blocks.STONE),
                        () -> pos + " is " + this.level.getBlockState(pos));
            }
        });
    }

    /** While a fill of the source is under way. Only a command that conflicts with it waits or is refused. */
    private void scheduleBusyBoxes(TickedChecks checks) {
        BoundingBox elsewhere = this.modeSource.moved(0, SIDE + 8, 0);
        BoundingBox elsewhereCopy = elsewhere.moved(0, 0, TWIN_OFFSET);
        BoundingBox small = BoundingBox.fromCorners(corner(elsewhere), corner(elsewhere).offset(3, 3, 3));
        BoundingBox smallMoved = small.moved(OFFSET, 0, 0);
        BoundingBox part = BoundingBox.fromCorners(this.last.offset(-3, -3, -3), this.last);
        BoundingBox partMoved = part.moved(0, 6, 0);
        checks.then("clone: what can't wait is refused during a fill of its source", () -> {
            this.vanilla(fill(this.source, "minecraft:stone"));
            this.vanilla(fill(this.destination, "minecraft:air"));
            this.vanilla(fill(elsewhere, "minecraft:stone"));
            this.replies.take();
            this.enter(fill(this.source, "minecraft:glass"));
            check(this.fills.size() == 1, "the fill is not under way");

            for (String refused : List.of(command(this.source, this.copyOf(this.first), " replace move"),
                    command(this.source, this.first.east(), " replace force"))) {
                this.enter(refused);
                List<String> said = this.replies.take();
                check(said.size() == 1 && said.getFirst().contains("still busy"), () -> refused + ": said " + said);
            }
            this.checkBox(this.source, Blocks.STONE);
            this.checkBox(this.destination, Blocks.AIR);

            this.enter(command(small, corner(smallMoved), " replace move"));
            this.checkReplies("a move elsewhere", "commands.clone.success[64]");
            this.checkBox(small, Blocks.AIR);
            this.checkBox(smallMoved, Blocks.STONE);

            // Whoever runs it goes on with the result at once, so it is never refused.
            this.enter("execute run " + command(part, corner(partMoved), " replace move"));
            this.checkReplies("a move that another command runs", "commands.clone.success[64]");
            this.checkBox(part, Blocks.AIR);
            this.checkBox(partMoved, Blocks.STONE);

            this.enter(command(elsewhere, corner(elsewhereCopy), " masked"));
            check(this.requests.size() == 1, "the clone elsewhere is not under way");
        });
        checks.await("clone: a clone elsewhere is done first", LIMIT, () -> {
            if (this.requests.size() > 0) {
                return false;
            }
            check(this.fills.size() == 1, "the clone waited for a fill that it has nothing to do with");
            return true;
        });
        checks.await("clone: the fill is done", LIMIT, () -> this.fills.size() == 0);
        checks.then("clone: the fill went over all of its box", () -> {
            this.checkBox(this.source, Blocks.GLASS);
            for (BlockPos pos : positions(elsewhere)) {
                check(this.isAt(pos.south(TWIN_OFFSET), small.isInside(pos) ? Blocks.AIR : Blocks.STONE),
                        () -> pos.south(TWIN_OFFSET) + " is " + this.level.getBlockState(pos.south(TWIN_OFFSET)));
            }
            for (BoundingBox region : List.of(elsewhere, elsewhereCopy, smallMoved, partMoved)) {
                this.vanilla(fill(region, "minecraft:air"));
            }
            this.replies.take();
        });
    }

    private void checkWholeModes() {
        this.vanilla(fill(this.source, "minecraft:stone"));
        this.vanilla(fill(this.destination, "minecraft:air"));
        this.replies.take();
        this.enter(command(this.source, this.copyOf(this.first), " replace move"));
        check(this.requests.size() == 0, "a move was put off");
        this.checkReplies("a move", "commands.clone.success[" + VOLUME + "]");
        this.checkBox(this.source, Blocks.AIR);
        this.checkBox(this.destination, Blocks.STONE);

        this.enter(command(this.destination, this.copyOf(this.first).west(), " replace force"));
        check(this.requests.size() == 0, "a clone into its own source was put off");
        this.checkReplies("boxes that overlap", "commands.clone.success[" + VOLUME + "]");
        this.checkBox(this.destination.moved(-1, 0, 0), Blocks.STONE);
        this.vanilla(fill(this.destination.moved(-1, 0, 0), "minecraft:air"));
    }

    /** {@code /execute store}, the next line of a function and a command block may never see half a clone. */
    private void checkObservedResults() {
        String clone = command(this.source, this.copyOf(this.first), "");
        this.vanilla(fill(this.source, "minecraft:stone"));
        this.enter("execute store result storage " + STORAGE + " changed int 1 run " + clone);
        this.checkDone(Blocks.STONE);
        int stored = this.server.getCommandStorage().get(STORAGE).getIntOr("changed", 0);
        check(stored == VOLUME, () -> "the stored result is " + stored);

        this.vanilla(fill(this.source, "minecraft:glass"));
        CommandFunction<CommandSourceStack> function = CommandFunction.fromLines(STORAGE,
                this.server.getFunctions().getDispatcher(), this.console,
                List.of(clone, fill(this.source, "minecraft:dirt")));
        this.server.getFunctions().execute(function, this.console);
        this.checkDone(Blocks.GLASS);
        this.checkBox(this.source, Blocks.DIRT);

        BlockPos blockPos = this.first.below(2);
        this.level.setBlockAndUpdate(blockPos, Blocks.COMMAND_BLOCK.defaultBlockState());
        CommandBlockEntity entity = (CommandBlockEntity) Objects.requireNonNull(this.level.getBlockEntity(blockPos));
        BaseCommandBlock commandBlock = entity.getCommandBlock();
        commandBlock.setCommand(clone);
        check(commandBlock.performCommand(this.level) && commandBlock.getSuccessCount() == 1,
                "the command block had no success");
        this.checkDone(Blocks.DIRT);
        this.level.setBlockAndUpdate(blockPos, Blocks.AIR.defaultBlockState());
    }

    private void checkDone(Block block) {
        check(this.requests.size() == 0, "a clone whose result is used was put off");
        this.checkBox(this.destination, block);
    }

    /**
     * The answer comes over TCP, for which the clone does not wait either. So a try can end before it, and is repeated
     * until the player was first.
     */
    private void scheduleBreak(TickedChecks checks) {
        checks.then("clone: a player breaks grass meanwhile", () -> {
            this.grass = this.placeForGrass();
            this.beginBreak();
        });
        checks.await("clone: the grass is broken before the clone is done", LIMIT, () -> {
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
            check(this.tries < MAX_TRIES, "no break was answered before the clone was done");
            this.beginBreak();
            return false;
        });
        checks.await("clone: the clone is done as well", LIMIT, () -> this.requests.size() == 0);
        checks.then("clone: clear the drops", () -> this.takeDrops(new BoundingBox(this.grass).inflatedBy(3)));
    }

    private void beginBreak() {
        this.level.setBlockAndUpdate(this.grass, Blocks.SHORT_GRASS.defaultBlockState());
        TestClient client = this.independence.clients().getFirst();
        this.mark = client.view().mark();
        this.enter(command(this.source, this.copyOf(this.first), ""));
        check(this.requests.size() == 1, "the clone is not under way");
        this.sequence = client.startBreaking(this.grass, Direction.UP);
    }

    private BlockPos placeForGrass() {
        BlockPos feet = this.builder.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-2, -1, -2), feet.offset(2, 1, 2))) {
            if (this.level.getBlockState(pos).isAir() && this.isAt(pos.below(), Blocks.GRASS_BLOCK)
                    && !pos.equals(feet)) {
                return pos.immutable();
            }
        }
        throw new AssertionError("no place for grass near " + feet);
    }

    private void end() {
        this.vanilla(fill(this.source, "minecraft:air"));
        this.vanilla(fill(this.destination, "minecraft:air"));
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
        check(this.requests.size() == 0 && this.fills.size() == 0, "a command of somebody else was put off");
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

    /** Where a block of the large source goes. */
    private BlockPos copyOf(BlockPos pos) {
        return pos.east(OFFSET);
    }

    private static BlockPos corner(BoundingBox region) {
        return new BlockPos(region.minX(), region.minY(), region.minZ());
    }

    private static Iterable<BlockPos> positions(BoundingBox region) {
        return BlockPos.betweenClosed(region.minX(), region.minY(), region.minZ(),
                region.maxX(), region.maxY(), region.maxZ());
    }

    private static String command(BoundingBox region, BlockPos to, String rest) {
        return "clone " + text(region) + " " + text(to) + rest;
    }

    private static String fill(BoundingBox region, String rest) {
        return "fill " + text(region) + " " + rest;
    }

    private static String text(BoundingBox region) {
        return region.minX() + " " + region.minY() + " " + region.minZ() + " "
                + region.maxX() + " " + region.maxY() + " " + region.maxZ();
    }

    private static String text(BlockPos pos) {
        return pos.getX() + " " + pos.getY() + " " + pos.getZ();
    }
}
