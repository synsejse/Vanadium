package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/** What comes of moving a box through the terrain ({@link MotionSolver}). */
public sealed interface MotionResult {
    /**
     * The box can move.
     *
     * @param displacement how far it gets. An axis that differs from the desired displacement has hit something.
     * @param dependence   whether blocks on the way have another shape for some entities. For those entities the
     *                     displacement is only what a box without an entity would do.
     */
    record Moved(Vec3 displacement, ShapeDependence dependence) implements MotionResult {
    }

    /**
     * Nothing is known about the motion before these sections are available.
     *
     * @param sections all that the sweep lacked. Once they are there, stepping up can turn out to need more.
     */
    record MissingTerrain(List<SectionPos> sections) implements MotionResult {
    }

    /**
     * The box would sweep more blocks than {@link MotionSolver#MAX_SWEPT_BLOCKS}. The caller moves it in several
     * shorter steps.
     *
     * @param blocks how many blocks it would sweep
     */
    record SweepTooLarge(double blocks) implements MotionResult {
    }
}
