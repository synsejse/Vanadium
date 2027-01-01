package com.synsenetwork.vanadium.action;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;

/**
 * The connections of one server that can go on before the next tick: a block action has arrived, or a turn has checked
 * one or worked out a move. Any thread adds a connection and wakes the server thread. That goes on with one connection
 * at each place where it is between two things, such as the ticks of two entities or two looks for other work while it
 * waits for a tick. It never waits for a connection here.
 */
public final class ReadyActions implements AutoCloseable {
    private final Thread serverThread;
    private final Queue<ReadySession> sessions = new ConcurrentLinkedQueue<>();

    /** The rest is the server thread's. What an action sets off can get to such a place again. */
    private boolean running;
    private boolean held;
    private boolean closed;

    public ReadyActions(Thread serverThread) {
        this.serverThread = serverThread;
    }

    /** Any thread. */
    void add(ReadySession session) {
        this.sessions.add(session);
        LockSupport.unpark(this.serverThread);
    }

    /** Goes on with the connection that has waited longest, if there is one. Server thread. */
    public void runNext() {
        if (this.running || this.held || this.closed) {
            return;
        }
        ReadySession session = this.sessions.poll();
        if (session == null) {
            return;
        }

        this.running = true;
        try {
            session.advance();
        } finally {
            this.running = false;
        }
        this.wakeForMore();
    }

    /** The server thread could otherwise sleep until the next tick, as one wake can stand for several sessions. */
    private void wakeForMore() {
        if (!this.sessions.isEmpty()) {
            LockSupport.unpark(this.serverThread);
        }
    }

    /**
     * Leaves all actions to the ticks while true. Only for tests, which change the world between the arrival of an
     * action and its tick. Server thread.
     */
    public void setHeld(boolean held) {
        this.held = held;
        this.wakeForMore();
    }

    /** When the server begins to stop, before it saves the players. Calling it again does nothing. Server thread. */
    @Override
    public void close() {
        this.closed = true;
        this.sessions.clear();
    }
}
