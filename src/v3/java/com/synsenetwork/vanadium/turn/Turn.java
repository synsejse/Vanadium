package com.synsenetwork.vanadium.turn;

/** What an owner does when it has its turn. Its {@link TurnPool} never runs two turns of one owner at the same time. */
@FunctionalInterface
public interface Turn {
    /**
     * Does one bounded step: takes what has arrived, and {@linkplain TurnHandle#signal signals} its own handle if
     * something is left. It may run without anything to do, so it checks what is due. What the owner keeps for itself
     * needs no synchronization: each turn sees what the one before it wrote.
     *
     * @param worker the thread it runs on, from 0 to {@link TurnPool#workerCount} - 1, for state that belongs to a
     *               worker; the owner's next turn may run on another one
     */
    void run(TurnHandle handle, int worker);
}
