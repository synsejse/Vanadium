package com.synsenetwork.vanadium.player;

/** What a turn finds out about a move ({@link MoveSolver}). */
sealed interface MoveResult permits SolvedMove, MoveResult.Unsolved {
    /** There is no answer, and the server thread does without one unless it comes in time. */
    enum Unsolved implements MoveResult {
        /** A block nearby needs more than captured shapes, or it takes the live player to know. */
        LEFT_TO_VANILLA,

        /** Terrain wasn't captured yet. It has been asked for. */
        MISSING_TERRAIN
    }
}
