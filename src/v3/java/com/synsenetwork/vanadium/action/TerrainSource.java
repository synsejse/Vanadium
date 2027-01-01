package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;

/** Where a turn reads a level's captured terrain: its {@code ColumnDirectory}, or what a test has instead. */
@FunctionalInterface
interface TerrainSource {
    /** Any thread. The plan depends on what is read. Once missing terrain is there, {@code owner} has another turn. */
    TerrainView view(Plan plan, TurnHandle owner);
}
