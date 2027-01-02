package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Where a strolling or hunting body walks in its turn: straight to its target as long as it can, which takes a few
 * lookups, and otherwise along a way that {@link PathSearch} finds. It stands while the search goes on, or while
 * terrain is missing for its next step, and is moved and pushed there like any other body. Each step of the way is
 * checked again in every turn on the ground, against the terrain as it is.
 *
 * <p>Keeps buffers between calls: one per worker, used by one thread at a time.
 */
final class MobNavigation {
    /** How far before itself a body that walks straight looks for ground, in blocks. */
    private static final double LOOK_AHEAD = 0.5;
    private static final double ARRIVAL_DISTANCE_SQUARED = 0.25;

    /** A walk, straight or on one way, that takes longer ends where the body is. */
    static final int MAX_WALK_TURNS = 200;
    /** The same for a search, and for terrain that is missing. A search needs 8 turns at most if it isn't held up. */
    private static final int MAX_WAITING_TURNS = 40;

    /** A body that was blocked for longer looks for a way. Long enough for a jump onto a block. */
    private static final int MAX_BLOCKED_TURNS = 8;
    /** A jump between higher blocks needs a body this near to the middle of its way, in blocks. */
    private static final double JUMPING_DISTANCE = 0.05;
    /** A body that is still not there after so many blocked turns, as in a crowd, jumps where it is. */
    private static final int MAX_ALIGNING_TURNS = 4;
    /** So many searches one stroll begins at most, as others push the body away or the terrain changes. */
    private static final int MAX_SEARCHES = 3;

    private final GroundTable ground;
    private final WalkableSteps steps;
    private final PathSearch search;

    /** Where the body walks in the turn of the last call, or null if it stands. */
    private @Nullable Vec3 heading;
    private boolean climbing;
    private boolean givenUp;

    MobNavigation(GroundTable ground) {
        this.ground = ground;
        this.steps = new WalkableSteps(ground);
        this.search = new PathSearch(this.steps);
    }

    /** What the body walks towards after {@link #advance}, or null if it stands. Its height doesn't matter. */
    @Nullable Vec3 heading() {
        return this.heading;
    }

    /** Whether it jumps if something is in its way. On a way around obstacles only where that leads up. */
    boolean isClimbing() {
        return this.climbing;
    }

    /** Whether the walk has ended in the last call because no way leads nearer to the target. */
    boolean hasGivenUp() {
        return this.givenUp;
    }

    /** Forgets where the last body walked. Before each body's turn, whether or not it walks. */
    void clear() {
        this.heading = null;
        this.climbing = false;
        this.givenUp = false;
    }

    /**
     * Goes on with a walk for one turn, after {@link #clear}.
     *
     * @param intent the body's for this turn, in which it walks
     */
    MobIntent advance(MobIntent intent, MobBody body, HostInput input, TerrainView terrain) {
        this.steps.begin(terrain);
        try {
            if (intent.route() instanceof MobRoute.Path path) {
                return this.follow(intent, path, body, input);
            }
            if (intent.route() instanceof MobRoute.Search begun) {
                // In the air it would only find out that it has come down elsewhere.
                return body.pose().onGround()
                        ? this.withResult(intent, this.search.resume(begun, body.traits(), input), intent.searches())
                        : intent;
            }
            return this.walkStraight(intent, body, input);
        } finally {
            this.steps.end();
        }
    }

    /**
     * Turns a walk on a way to another target. The body stays on the way that it has if the first slice of a search
     * finds no other, so it never has to stand for this. Before {@link #advance}, for a body on the ground.
     */
    MobIntent redirect(MobIntent intent, double targetX, double targetZ, MobBody body, HostInput input,
                       TerrainView terrain) {
        this.steps.begin(terrain);
        try {
            return this.search.begin(body, targetX, targetZ, input) instanceof MobRoute.Path path
                    ? intent.walkTo(targetX, targetZ, MAX_WALK_TURNS).withRoute(path, MAX_WALK_TURNS, 1) : intent;
        } finally {
            this.steps.end();
        }
    }

    /** Whether a body on the ground can take its next step in that direction, along x and z, as a straight walk may. */
    boolean isSafe(MobBody body, Vec3 direction, TerrainView terrain) {
        this.steps.begin(terrain);
        try {
            // Further than it looks.
            return this.groundAhead(body, direction.x * 2.0, direction.z * 2.0) == GroundTable.Support.SUPPORTED;
        } finally {
            this.steps.end();
        }
    }

    private MobIntent walkStraight(MobIntent intent, MobBody body, HostInput input) {
        MobPose pose = body.pose();
        double distanceX = intent.targetX() - pose.position().x;
        double distanceZ = intent.targetZ() - pose.position().z;
        if (distanceX * distanceX + distanceZ * distanceZ < ARRIVAL_DISTANCE_SQUARED) {
            return intent.stand();
        }

        if (pose.onGround()) {
            GroundTable.Support ahead = this.groundAhead(body, distanceX, distanceZ);
            if (ahead == GroundTable.Support.MISSING) {
                return waiting(intent);
            }
            if (ahead == GroundTable.Support.UNSUPPORTED || intent.blockedTurns() > MAX_BLOCKED_TURNS) {
                return this.beginSearch(intent, body, input);
            }
        }
        this.heading = new Vec3(intent.targetX(), pose.position().y, intent.targetZ());
        this.climbing = true;
        return intent;
    }

    private MobIntent follow(MobIntent intent, MobRoute.Path path, MobBody body, HostInput input) {
        MobPose pose = body.pose();
        if (!pose.onGround()) {
            this.heading = path.ahead(pose.position());
            return intent;
        }

        float stepHeight = body.traits().stepHeight();
        Vec3 position = pose.position();
        if (path.isAstray(position, stepHeight + GroundTable.TOUCH_TOLERANCE)
                || intent.blockedTurns() > MAX_BLOCKED_TURNS) {
            return this.beginSearch(intent, body, input);
        }
        // Below the end of a step up it still has to jump.
        if (path.hasReached(position) && path.to().y - position.y <= stepHeight) {
            if (path.isLastStep()) {
                return intent.stand();
            }
            path = path.afterStep();
            intent = intent.withRoute(path, intent.walkTurns(), intent.searches());
        }

        Vec3 from = path.from();
        Vec3 to = path.to();
        double landing = this.steps.step(body.traits(), Mth.floor(from.x), from.y, Mth.floor(from.z),
                Mth.floor(to.x) - Mth.floor(from.x), Mth.floor(to.z) - Mth.floor(from.z));
        if (this.steps.isMissing()) {
            return waiting(intent);
        }
        if (!WalkableSteps.isSame(landing, to.y)) {
            return this.beginSearch(intent, body, input);
        }
        this.heading = path.ahead(position);
        this.climbing = to.y - position.y > stepHeight
                && (path.beside(position) < JUMPING_DISTANCE || intent.blockedTurns() > MAX_ALIGNING_TURNS);
        return intent;
    }

    private MobIntent beginSearch(MobIntent intent, MobBody body, HostInput input) {
        if (intent.searches() == MAX_SEARCHES) {
            this.givenUp = true;
            return intent.stand();
        }
        return this.withResult(intent.withTurns(MAX_WAITING_TURNS, 0),
                this.search.begin(body, intent.targetX(), intent.targetZ(), input), intent.searches() + 1);
    }

    /** What becomes of a walk after a slice of its search. A path is first followed in the next turn. */
    private MobIntent withResult(MobIntent intent, @Nullable MobRoute route, int searches) {
        if (route == null) {
            this.givenUp = true;
            return intent.stand();
        }
        int turns = route instanceof MobRoute.Path ? MAX_WALK_TURNS : intent.walkTurns();
        return intent.withRoute(route, turns, searches);
    }

    /** Stands until terrain is there, but not for long: that of a chunk that isn't loaded never comes. */
    private static MobIntent waiting(MobIntent intent) {
        return intent.withTurns(Math.min(intent.walkTurns(), MAX_WAITING_TURNS), intent.blockedTurns());
    }

    /** Whether the next blocks in that direction are safe, and there is ground no further down than a step. */
    private GroundTable.Support groundAhead(MobBody body, double directionX, double directionZ) {
        Vec3 position = body.pose().position();
        // No further than the target, where the body stops.
        double scale = Math.min(1.0,
                (body.traits().width() / 2.0 + LOOK_AHEAD) / Math.hypot(directionX, directionZ));
        int blockX = Mth.floor(position.x + directionX * scale);
        int blockZ = Mth.floor(position.z + directionZ * scale);
        int feetY = Mth.floor(position.y + GroundTable.TOUCH_TOLERANCE);
        for (int blockY = feetY + 1; blockY >= feetY - 1 - WalkableSteps.MAX_STEP_DOWN; blockY--) {
            TerrainBlock block = GroundTable.block(this.steps, blockX, blockY, blockZ);
            if (block == null) {
                return GroundTable.Support.MISSING;
            }
            if (!this.ground.isSupported(block.stateId())) {
                return GroundTable.Support.UNSUPPORTED;
            }
            if (blockY <= feetY && !block.shape().isEmpty()) {
                return GroundTable.Support.SUPPORTED;
            }
        }
        return GroundTable.Support.UNSUPPORTED;
    }
}
