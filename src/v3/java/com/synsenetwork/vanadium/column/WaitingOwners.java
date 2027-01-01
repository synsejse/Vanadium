package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.function.Consumer;

/**
 * The owners that wait for one section, each once however often it asks. Any thread. They only get more, so this is a
 * binary tree by the bits of their hash in which a free place is filled once: an owner costs one node, and whoever
 * loses a place goes on below the winner instead of trying again.
 */
final class WaitingOwners {
    private static final VarHandle ZERO;
    private static final VarHandle ONE;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            ZERO = lookup.findVarHandle(Node.class, "zero", Node.class);
            ONE = lookup.findVarHandle(Node.class, "one", Node.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final class Node {
        /** Null in the root only. */
        private final @Nullable TurnHandle owner;

        /** Those below whose next bit is 0, which also comes after the last bit of a hash. */
        private volatile @Nullable Node zero;
        private volatile @Nullable Node one;

        private Node(@Nullable TurnHandle owner) {
            this.owner = owner;
        }
    }

    private final Node root = new Node(null);

    /** Once it returns, every {@link #forEach} that begins finds the owner. */
    void add(TurnHandle owner) {
        this.add(owner, System.identityHashCode(owner));
    }

    /**
     * For tests, which make owners collide.
     *
     * @param hash the same every time for an owner
     */
    void add(TurnHandle owner, int hash) {
        Node created = null;
        Node node = this.root;
        for (int bits = hash; node.owner != owner; bits >>>= 1) {
            boolean isOne = (bits & 1) != 0;
            Node next = isOne ? node.one : node.zero;
            if (next == null) {
                if (created == null) {
                    created = new Node(owner);
                }
                next = (Node) (isOne ? ONE : ZERO).compareAndExchange(node, (Node) null, created);
                if (next == null) {
                    return;
                }
            }
            node = next;
        }
    }

    /** May miss an owner that is added meanwhile. */
    void forEach(Consumer<TurnHandle> action) {
        visit(this.root, action);
    }

    /** Calls itself only below a bit that is 1, so at most 32 deep, also where all hashes are the same. */
    private static void visit(Node top, Consumer<TurnHandle> action) {
        for (Node node = top; node != null; node = node.zero) {
            if (node.owner != null) {
                action.accept(node.owner);
            }
            Node one = node.one;
            if (one != null) {
                visit(one, action);
            }
        }
    }
}
