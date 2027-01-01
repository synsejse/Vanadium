package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.inventory.ContainerInventory;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.turn.TurnHandle;

import java.util.ArrayList;
import java.util.List;

/**
 * A container as the hoppers' turns know it: where its image is, and whose turns can go on once that changes. The live
 * one is {@link MirroredContainer}'s. Any thread reads it, and only the server thread changes the turns.
 */
final class SharedContainer {
    /** The same one for as long as the container has users, which keep it. */
    final Slot<ContainerInventory> slot;

    /** Replaced as a whole. Retired turns in an old list ignore the signal. */
    private volatile List<TurnHandle> turns = List.of();

    SharedContainer(Slot<ContainerInventory> slot) {
        this.slot = slot;
    }

    /** Server thread, before it signals the turn for the first time: until then the turn can miss changes. */
    void add(TurnHandle turn) {
        List<TurnHandle> changed = new ArrayList<>(this.turns);
        changed.add(turn);
        this.turns = List.copyOf(changed);
    }

    /** Server thread. */
    void remove(TurnHandle turn) {
        List<TurnHandle> changed = new ArrayList<>(this.turns);
        changed.remove(turn);
        this.turns = List.copyOf(changed);
    }

    /** After the image has changed. */
    void signal() {
        for (TurnHandle turn : this.turns) {
            turn.signal();
        }
    }

    /** {@link #signal} by a turn that changed the image and knows when it is due itself. */
    void signalOthers(TurnHandle own) {
        for (TurnHandle turn : this.turns) {
            if (turn != own) {
                turn.signal();
            }
        }
    }
}
