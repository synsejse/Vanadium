package com.synsenetwork.vanadium.terrain;

/**
 * For which entities a block has another collision shape than the captured one. Each value includes the ones before it.
 */
public enum ShapeDependence {
    /** The captured shape is every entity's. */
    NONE,

    /** A source block of a fluid, which carries entities that stand on fluids, such as striders on lava. */
    FLUID_WALKERS,

    /** The shape depends on the entity's position, pose or equipment, as scaffolding's and powder snow's do. */
    ANY_ENTITY
}
