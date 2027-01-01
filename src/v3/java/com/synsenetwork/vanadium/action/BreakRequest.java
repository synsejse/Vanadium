package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.session.PredictedAction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import org.jspecify.annotations.Nullable;

/** One block that a player breaks, on its way from the host to the player's turn and back. */
final class BreakRequest {
    /** What the turn found. */
    enum Verdict {
        /** The block was within reach, and still the one of the input. */
        POSSIBLE,
        /** Nobody has copied that terrain yet, so the host has to decide alone. The next break there has it. */
        UNCHECKED,
        REFUSED
    }

    final BreakInput input;

    /** Hears of the verdict. */
    private final ReadySession session;

    /** The host's: the input that vanilla gets in the end, its place in the acknowledgements, and when it came. */
    final ServerboundPlayerActionPacket packet;
    final PredictedAction receipt;
    final long openedTick;

    /** Null until the turn has answered. Written by the turn. */
    private volatile @Nullable Verdict verdict;

    /** The host has settled it and wants no answer. Written by the host. */
    private volatile boolean settled;

    BreakRequest(BreakInput input, ServerboundPlayerActionPacket packet, PredictedAction receipt, long openedTick,
                 ReadySession session) {
        this.input = input;
        this.session = session;
        this.packet = packet;
        this.receipt = receipt;
        this.openedTick = openedTick;
    }

    @Nullable Verdict verdict() {
        return this.verdict;
    }

    /** Turn. Wakes the host, which settles the request between two ticks if it can. */
    void answer(Verdict verdict) {
        this.verdict = verdict;
        this.session.announce();
    }

    boolean isSettled() {
        return this.settled;
    }

    void markSettled() {
        this.settled = true;
    }
}
