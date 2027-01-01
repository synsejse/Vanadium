package com.synsenetwork.vanadium.save;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * What clients of RCON and of the management server have the server thread do while their own threads wait. In vanilla
 * such a call can stay in the server's queue for ever once the server stops, and the server then waits for the thread
 * that waits for it. Here a server that stops refuses the calls that have not begun, and all later ones.
 *
 * <p>Each call is either run or refused, and never both: that is up to whoever takes it out of {@link #waiting}. There
 * are no more of them than threads of clients, because each thread waits for its call.
 *
 * <p>The dedicated server owns it and closes it as the first step of its stop. Any thread, except for {@link #close}.
 * It knows nothing of Minecraft, so that unit tests can decide when the server gets to a call.
 */
public final class ClientCalls implements AutoCloseable {
    /**
     * Where the calls wait for the server thread. This is no {@code Executor}, so that nobody can take it for one that
     * runs any job on threads of its own: what is in here uses the live server.
     */
    @FunctionalInterface
    public interface ServerQueue {
        /** Has the server thread run the call later, and never runs it on the thread that hands it in. Any thread. */
        void add(Runnable call);
    }

    private final class Call<T> implements Runnable {
        private final Supplier<T> method;
        private final Supplier<T> refusal;
        private final CompletableFuture<T> result = new CompletableFuture<>();

        private Call(Supplier<T> method, Supplier<T> refusal) {
            this.method = method;
            this.refusal = refusal;
        }

        /** The server's queue may still get to it after it was refused. */
        @Override
        public void run() {
            this.answer(this.method);
        }

        private void refuse() {
            this.answer(this.refusal);
        }

        private void answer(Supplier<T> answer) {
            if (!ClientCalls.this.waiting.remove(this)) {
                return;
            }
            try {
                this.result.complete(answer.get());
            } catch (Throwable t) {
                // As CompletableFuture.supplyAsync does. The client gets it.
                this.result.completeExceptionally(t);
            }
        }
    }

    private final Thread serverThread;
    private final ServerQueue serverQueue;

    private final Set<Call<?>> waiting = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public ClientCalls(Thread serverThread, ServerQueue serverQueue) {
        this.serverThread = serverThread;
        this.serverQueue = serverQueue;
    }

    /**
     * Runs the method on the server thread. Who calls from there gets the result at once, also while the server stops.
     *
     * @param refusal gives the result, or throws it, if the server stops before the method has begun
     */
    public <T> CompletableFuture<T> submit(Supplier<T> method, Supplier<T> refusal) {
        if (Thread.currentThread() == this.serverThread) {
            return CompletableFuture.completedFuture(method.get());
        }

        Call<T> call = new Call<>(method, refusal);
        // Before the look at closed: a server that closes in between finds the call.
        this.waiting.add(call);
        if (this.closed) {
            call.refuse();
        } else {
            try {
                this.serverQueue.add(call);
            } catch (RuntimeException failure) {
                // A concurrent close or a call that already started owns its answer.
                if (this.waiting.remove(call)) {
                    call.result.completeExceptionally(failure);
                }
            }
        }
        return call.result;
    }

    /** Server thread. A second call does nothing. */
    @Override
    public void close() {
        this.closed = true;
        for (Call<?> call : this.waiting) {
            call.refuse();
        }
    }
}
