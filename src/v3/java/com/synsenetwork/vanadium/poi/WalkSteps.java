package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The places that a villager gets to from another in one step: vanilla's {@code WalkNodeEvaluator} on captured terrain,
 * for a body narrower than a block that swims and opens doors. The world border is not part of it.
 *
 * <p>Keeps what it has found out for as long as one search lasts, and sections only from {@link #begin} to
 * {@link #end}. Used by one thread at a time.
 */
final class WalkSteps {
    /** What {@link #neighbours} finds at most. */
    static final int MAX_NEIGHBOURS = 8;

    private static final PathType[] TYPES = PathType.values();

    /** Each is followed by the one clockwise of it. */
    private static final Direction[] DIRECTIONS =
            {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    /** Vanilla's distance of the jumping body from the ground and from what is above it, in blocks. */
    private static final double JUMP_GROUND_GAP = 0.001;
    private static final double JUMP_HEAD_GAP = 0.002;

    /** Overlaps up to this size don't count, in blocks. */
    private static final double TOLERANCE = 1.0E-7;

    /** So many sections along x and z, and half as many along y, each have a place of their own. */
    private static final int CACHE_WIDTH = 4;
    private static final int CACHED_SECTIONS = CACHE_WIDTH * CACHE_WIDTH * CACHE_WIDTH / 2;

    private final WalkTable table;
    private final Walker walker;
    private final LongSet loadedChunks;

    /** The places and path types that the search has come across, by packed block position. */
    private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<PathType> types = new Long2ObjectOpenHashMap<>();

    private final @Nullable Node[] straight = new Node[DIRECTIONS.length];

    /** What this reads, null outside of a use. */
    private @Nullable TerrainView terrain;
    private final @Nullable TerrainSection[] sections = new TerrainSection[CACHED_SECTIONS];
    private boolean missing;

    /** @param loadedChunks packed positions; the others are empty, as in vanilla's searches. Nobody changes it */
    WalkSteps(WalkTable table, Walker walker, LongSet loadedChunks) {
        this.table = table;
        this.walker = walker;
        this.loadedChunks = loadedChunks;
    }

    /** Begins a use, which has to {@link #end} in the same turn. */
    void begin(TerrainView terrain) {
        this.terrain = terrain;
        this.missing = false;
    }

    /** Lets go of the terrain. */
    void end() {
        this.terrain = null;
        Arrays.fill(this.sections, null);
    }

    /** Whether terrain was missing for an answer since {@link #begin}, which then says nothing. Ask again later. */
    boolean isMissing() {
        return this.missing;
    }

    /** Where the villager's way begins, or null if terrain is missing. */
    @Nullable Node start() {
        Vec3 position = this.walker.position();
        int blockX = Mth.floor(position.x);
        int blockZ = Mth.floor(position.z);
        int startY = this.startY(blockX, blockZ);
        if (!this.canStartAt(blockX, startY, blockZ)) {
            AABB box = this.walker.box();
            int[] cornersX = {Mth.floor(box.minX), Mth.floor(box.maxX)};
            int[] cornersZ = {Mth.floor(box.minZ), Mth.floor(box.maxZ)};
            for (int x : cornersX) {
                for (int z : cornersZ) {
                    if (this.canStartAt(x, startY, z)) {
                        return this.startNode(x, startY, z);
                    }
                }
            }
        }
        return this.startNode(blockX, startY, blockZ);
    }

    private int startY(int blockX, int blockZ) {
        int y = Mth.floor(this.walker.position().y);
        if (this.walker.floating()) {
            while (this.table.isFloatable(this.stateId(blockX, y, blockZ))) {
                y++;
            }
            return y - 1;
        }
        if (this.walker.onGround()) {
            return Mth.floor(this.walker.position().y + 0.5);
        }

        y++;
        while (y > this.walker.minY() && !this.missing
                && !this.table.isSolid(this.stateId(blockX, y - 1, blockZ))) {
            y--;
        }
        return y;
    }

    private boolean canStartAt(int x, int y, int z) {
        PathType type = this.pathType(x, y, z);
        return type != PathType.OPEN && this.walker.cost(type) >= 0.0F;
    }

    private @Nullable Node startNode(int x, int y, int z) {
        PathType type = this.pathType(x, y, z);
        if (this.missing) {
            return null;
        }
        Node node = this.node(x, y, z);
        node.type = type;
        node.costMalus = this.walker.cost(type);
        return node;
    }

    /**
     * Finds the places one step from another that aren't closed, and returns how many there are. While terrain is
     * missing it notes nothing about the places that depend on it, so the same question can be asked again.
     *
     * @param found gets {@link #MAX_NEIGHBOURS} at most
     */
    int neighbours(@Nullable Node[] found, Node from) {
        PathType type = this.pathType(from.x, from.y, from.z);
        boolean canJump = this.walker.cost(this.pathType(from.x, from.y + 1, from.z)) >= 0.0F
                && type != PathType.STICKY_HONEY;
        int jump = canJump ? Mth.floor(Math.max(1.0F, this.walker.stepHeight())) : 0;
        double height = this.floorLevel(from.x, from.y, from.z);

        int count = 0;
        for (int i = 0; i < DIRECTIONS.length; i++) {
            Direction direction = DIRECTIONS[i];
            Node node = this.stepTo(from.x + direction.getStepX(), from.y, from.z + direction.getStepZ(), jump, height,
                    direction, type);
            this.straight[i] = node;
            if (node != null && !node.closed && (node.costMalus >= 0.0F || from.costMalus < 0.0F)) {
                found[count++] = node;
            }
        }
        for (int i = 0; i < DIRECTIONS.length; i++) {
            Direction direction = DIRECTIONS[i];
            int next = (i + 1) % DIRECTIONS.length;
            if (!this.canCutCorner(from, this.straight[i], this.straight[next])) {
                continue;
            }
            Node node = this.stepTo(from.x + direction.getStepX() + DIRECTIONS[next].getStepX(), from.y,
                    from.z + direction.getStepZ() + DIRECTIONS[next].getStepZ(), jump, height, direction, type);
            if (node != null && !node.closed && node.type != PathType.WALKABLE_DOOR && node.costMalus >= 0.0F) {
                found[count++] = node;
            }
        }
        return count;
    }

    /** Whether the blocks on both sides let a body through diagonally. */
    private boolean canCutCorner(Node from, @Nullable Node first, @Nullable Node second) {
        if (first == null || second == null || first.y > from.y || second.y > from.y
                || first.type == PathType.WALKABLE_DOOR || second.type == PathType.WALKABLE_DOOR) {
            return false;
        }
        boolean betweenPosts = first.type == PathType.FENCE && second.type == PathType.FENCE
                && this.walker.width() < 0.5;
        return (first.y < from.y || first.costMalus >= 0.0F || betweenPosts)
                && (second.y < from.y || second.costMalus >= 0.0F || betweenPosts);
    }

    /**
     * Vanilla's {@code findAcceptedNode}: where a body comes to stand that moves to a block, or null for nowhere.
     *
     * @param jump       how many blocks up it may still try
     * @param fromHeight where its feet were, as an absolute y coordinate
     * @param fromType   of the block where it was
     */
    private @Nullable Node stepTo(int x, int y, int z, int jump, double fromHeight, Direction direction,
                                  PathType fromType) {
        if (this.floorLevel(x, y, z) - fromHeight > this.walker.jumpHeight()) {
            return null;
        }
        PathType type = this.pathType(x, y, z);
        if (this.missing) {
            return null;
        }

        float cost = this.walker.cost(type);
        Node node = cost >= 0.0F ? this.nodeOf(x, y, z, type, cost) : null;
        if (isPartlySolid(fromType) && node != null && !this.canMoveFreelyTo(node)) {
            node = null;
        }
        if (this.missing) {
            return null;
        }
        if (type == PathType.WALKABLE) {
            return node;
        }

        if (node == null && jump > 0 && type != PathType.FENCE && type != PathType.UNPASSABLE_RAIL
                && type != PathType.TRAPDOOR && type != PathType.POWDER_SNOW) {
            return this.jumpTo(x, y, z, jump, fromHeight, direction, fromType);
        }
        if (type == PathType.OPEN) {
            return this.groundBelow(x, y, z);
        }
        if (isPartlySolid(type) && node == null) {
            node = this.node(x, y, z);
            node.closed = true;
            node.type = type;
            node.costMalus = type.getMalus();
        }
        return node;
    }

    private static boolean isPartlySolid(PathType type) {
        return type == PathType.FENCE || type == PathType.DOOR_WOOD_CLOSED || type == PathType.DOOR_IRON_CLOSED;
    }

    private @Nullable Node jumpTo(int x, int y, int z, int jump, double fromHeight, Direction direction,
                                  PathType fromType) {
        Node above = this.stepTo(x, y + 1, z, jump - 1, fromHeight, direction, fromType);
        if (above == null || above.type != PathType.OPEN && above.type != PathType.WALKABLE) {
            return above;
        }

        int fromX = x - direction.getStepX();
        int fromZ = z - direction.getStepZ();
        double half = this.walker.width() / 2.0;
        AABB rising = new AABB(fromX + 0.5 - half, this.floorLevel(fromX, y + 1, fromZ) + JUMP_GROUND_GAP,
                fromZ + 0.5 - half, fromX + 0.5 + half,
                this.walker.height() + this.floorLevel(above.x, above.y, above.z) - JUMP_HEAD_GAP, fromZ + 0.5 + half);
        return this.collides(rising) || this.missing ? null : above;
    }

    /** Where a body lands that walks over an edge. */
    private @Nullable Node groundBelow(int x, int y, int z) {
        for (int below = y - 1; below >= this.walker.minY(); below--) {
            if (y - below > this.walker.maxFall()) {
                return this.blockedNode(x, below, z);
            }

            PathType type = this.pathType(x, below, z);
            if (this.missing) {
                return null;
            }
            if (type != PathType.OPEN) {
                float cost = this.walker.cost(type);
                return cost >= 0.0F ? this.nodeOf(x, below, z, type, cost) : this.blockedNode(x, below, z);
            }
        }
        return this.blockedNode(x, y, z);
    }

    private Node node(int x, int y, int z) {
        long position = BlockPos.asLong(x, y, z);
        Node node = this.nodes.get(position);
        if (node == null) {
            node = new Node(x, y, z);
            this.nodes.put(position, node);
        }
        return node;
    }

    private Node nodeOf(int x, int y, int z, PathType type, float cost) {
        Node node = this.node(x, y, z);
        node.type = type;
        node.costMalus = Math.max(node.costMalus, cost);
        return node;
    }

    private Node blockedNode(int x, int y, int z) {
        Node node = this.node(x, y, z);
        node.type = PathType.BLOCKED;
        node.costMalus = -1.0F;
        return node;
    }

    /** Where feet stand in a block, as an absolute y coordinate. */
    private double floorLevel(int x, int y, int z) {
        return this.table.isFloatable(this.stateId(x, y, z))
                ? y + 0.5
                : y - 1 + this.table.top(this.stateId(x, y - 1, z));
    }

    /** The path type of a body that stands there, with all blocks that it is in. */
    private PathType pathType(int x, int y, int z) {
        long position = BlockPos.asLong(x, y, z);
        PathType known = this.types.get(position);
        if (known != null) {
            return known;
        }

        PathType type = this.typeForBody(x, y, z);
        if (!this.missing) {
            this.types.put(position, type);
        }
        return type;
    }

    private PathType typeForBody(int x, int y, int z) {
        // A bit per type: a set for each place would be most of what a search allocates.
        int found = 0;
        for (int i = 0; i < Mth.floor(this.walker.height() + 1.0F); i++) {
            PathType type = this.blockType(x, y + i, z);
            if (type == PathType.DOOR_WOOD_CLOSED) {
                type = PathType.WALKABLE_DOOR;
            } else if (type == PathType.RAIL && !this.isOnRail()) {
                type = PathType.UNPASSABLE_RAIL;
            }
            found |= 1 << type.ordinal();
        }
        if (Integer.bitCount(found) == 1) {
            return TYPES[Integer.numberOfTrailingZeros(found)];
        }
        if ((found & 1 << PathType.FENCE.ordinal()) != 0) {
            return PathType.FENCE;
        }
        if ((found & 1 << PathType.UNPASSABLE_RAIL.ordinal()) != 0) {
            return PathType.UNPASSABLE_RAIL;
        }

        PathType worst = PathType.BLOCKED;
        float worstCost = this.walker.cost(worst);
        for (int rest = found; rest != 0; rest &= rest - 1) {
            PathType type = TYPES[Integer.numberOfTrailingZeros(rest)];
            float cost = this.walker.cost(type);
            if (cost < 0.0F) {
                return type;
            }
            if (cost >= worstCost) {
                worst = type;
                worstCost = cost;
            }
        }
        return worst != PathType.OPEN && worstCost == 0.0F && this.blockType(x, y, z) == PathType.OPEN
                ? PathType.OPEN : worst;
    }

    private boolean isOnRail() {
        BlockPos feet = BlockPos.containing(this.walker.position());
        return this.blockType(feet.getX(), feet.getY(), feet.getZ()) == PathType.RAIL
                || this.blockType(feet.getX(), feet.getY() - 1, feet.getZ()) == PathType.RAIL;
    }

    /** Vanilla's {@code getPathTypeStatic}: the type of one block with what is below and beside it. */
    private PathType blockType(int x, int y, int z) {
        PathType type = this.stateType(x, y, z);
        if (type != PathType.OPEN || y <= this.walker.minY()) {
            return type;
        }
        PathType below = this.stateType(x, y - 1, z);
        return switch (below) {
            case OPEN, WATER, LAVA, WALKABLE -> PathType.OPEN;
            case FIRE, DAMAGING, STICKY_HONEY, DAMAGE_CAUTIOUS -> below;
            case POWDER_SNOW -> PathType.ON_TOP_OF_POWDER_SNOW;
            case TRAPDOOR -> PathType.ON_TOP_OF_TRAPDOOR;
            default -> this.typeBesideNeighbours(x, y, z);
        };
    }

    private PathType typeBesideNeighbours(int x, int y, int z) {
        for (int offsetX = -1; offsetX <= 1; offsetX++) {
            for (int offsetY = -1; offsetY <= 1; offsetY++) {
                for (int offsetZ = -1; offsetZ <= 1; offsetZ++) {
                    if (offsetX == 0 && offsetZ == 0) {
                        continue;
                    }
                    switch (this.stateType(x + offsetX, y + offsetY, z + offsetZ)) {
                        case DAMAGING -> {
                            return PathType.DAMAGING_IN_NEIGHBOR;
                        }
                        case FIRE, LAVA -> {
                            return PathType.FIRE_IN_NEIGHBOR;
                        }
                        case WATER -> {
                            return PathType.WATER_BORDER;
                        }
                        case DAMAGE_CAUTIOUS -> {
                            return PathType.DAMAGE_CAUTIOUS;
                        }
                        default -> {
                        }
                    }
                }
            }
        }
        return PathType.WALKABLE;
    }

    /** Whether the body gets straight from where it is to a place, as vanilla asks beside fences and doors. */
    private boolean canMoveFreelyTo(Node place) {
        AABB box = this.walker.box();
        Vec3 position = this.walker.position();
        Vec3 way = new Vec3(place.x - position.x + box.getXsize() / 2.0, place.y - position.y + box.getYsize() / 2.0,
                place.z - position.z + box.getZsize() / 2.0);
        int steps = Mth.ceil(way.length() / box.getSize());
        Vec3 step = way.scale(1.0F / steps);
        for (int i = 0; i < steps; i++) {
            box = box.move(step);
            if (this.collides(box)) {
                return false;
            }
        }
        return true;
    }

    private boolean collides(AABB box) {
        // A fence reaches into the block above it. Nothing with a fixed shape reaches out to the side.
        for (int y = Mth.floor(box.minY) - 1; y <= Mth.floor(box.maxY); y++) {
            for (int x = Mth.floor(box.minX); x <= Mth.floor(box.maxX); x++) {
                for (int z = Mth.floor(box.minZ); z <= Mth.floor(box.maxZ); z++) {
                    if (overlaps(this.table.boxes(this.stateId(x, y, z)), box, x, y, z)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean overlaps(double[] boxes, AABB box, int x, int y, int z) {
        for (int i = 0; i < boxes.length; i += WalkTable.BOX_SIZE) {
            if (overlap(boxes[i] + x, boxes[i + 3] + x, box.minX, box.maxX)
                    && overlap(boxes[i + 1] + y, boxes[i + 4] + y, box.minY, box.maxY)
                    && overlap(boxes[i + 2] + z, boxes[i + 5] + z, box.minZ, box.maxZ)) {
                return true;
            }
        }
        return false;
    }

    private static boolean overlap(double firstMin, double firstMax, double secondMin, double secondMax) {
        return Math.min(firstMax, secondMax) - Math.max(firstMin, secondMin) > TOLERANCE;
    }

    private PathType stateType(int x, int y, int z) {
        return this.table.type(this.stateId(x, y, z));
    }

    /** The block state id at block coordinates. Air where terrain is missing, which {@link #isMissing} then says. */
    private int stateId(int x, int y, int z) {
        TerrainSection section = this.section(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                SectionPos.blockToSectionCoord(z));
        if (section == null) {
            this.missing = true;
            return TerrainBlock.AIR.stateId();
        }
        return section.stateId(x, y, z);
    }

    private @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        int mask = CACHE_WIDTH - 1;
        int index = ((sectionY & CACHE_WIDTH / 2 - 1) * CACHE_WIDTH + (sectionZ & mask)) * CACHE_WIDTH
                + (sectionX & mask);
        TerrainSection cached = this.sections[index];
        if (cached != null && cached.sectionX() == sectionX && cached.sectionY() == sectionY
                && cached.sectionZ() == sectionZ) {
            return cached;
        }
        if (this.terrain == null) {
            throw new IllegalStateException("terrain is only read between begin and end");
        }

        TerrainSection section = this.loadedChunks.contains(ChunkPos.pack(sectionX, sectionZ))
                ? this.terrain.section(sectionX, sectionY, sectionZ)
                : TerrainSection.air(sectionX, sectionY, sectionZ);
        if (section != null) {
            this.sections[index] = section;
        }
        return section;
    }

    /**
     * The places from where the villager is to the end of a way that it gets onto with one step at most, each step
     * asked anew. Null if it can't follow the way. Costs as much as one visit of a search for each place. Only for new
     * steps, which no search has closed places of.
     *
     * @param places packed block positions, one step from each to the next
     */
    @Nullable List<Node> follow(long[] places) {
        Node start = this.start();
        if (start == null) {
            return null;
        }

        Node[] found = new Node[MAX_NEIGHBOURS];
        int count = this.neighbours(found, start);
        int joined = places.length - 1;
        while (joined >= 0 && places[joined] != start.asBlockPos().asLong()
                && !contains(found, count, places[joined])) {
            joined--;
        }
        if (joined < 0) {
            return null;
        }

        List<Node> followed = new ArrayList<>();
        if (places[joined] != start.asBlockPos().asLong()) {
            followed.add(start);
        }
        followed.add(this.nodes.get(places[joined]));
        for (int i = joined; i < places.length - 1; i++) {
            count = this.neighbours(found, this.nodes.get(places[i]));
            if (!contains(found, count, places[i + 1])) {
                return null;
            }
            followed.add(this.nodes.get(places[i + 1]));
        }
        return followed;
    }

    private static boolean contains(@Nullable Node[] nodes, int count, long place) {
        for (int i = 0; i < count; i++) {
            Node node = nodes[i];
            if (node != null && BlockPos.asLong(node.x, node.y, node.z) == place) {
                return true;
            }
        }
        return false;
    }
}
