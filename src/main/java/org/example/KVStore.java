package org.example;


import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * In-memory Key-Value Store with full transaction support.
 *
 * <p>Operations:
 * <ul>
 *   <li>{@link #set(String, String)}    – store a key/value pair</li>
 *   <li>{@link #get(String)}            – retrieve a value (Optional)</li>
 *   <li>{@link #delete(String)}         – remove a key</li>
 *   <li>{@link #begin()}                – open a new transaction</li>
 *   <li>{@link #commit()}               – commit the innermost transaction</li>
 *   <li>{@link #rollback()}             – discard the innermost transaction</li>
 * </ul>
 *
 * <p>Nested transactions are supported. Each {@code begin()} pushes a new
 * write-layer onto an internal stack. {@code commit()} merges that layer into
 * the one below (or into the committed store for the outermost transaction).
 * {@code rollback()} simply discards the top layer.
 *
 * <p>Deletes inside a transaction are recorded as tombstones so they remain
 * reversible until committed.
 */
public class KVStore {

    // -----------------------------------------------------------------------
    // Tombstone sentinel – marks a key as deleted inside a transaction layer
    // -----------------------------------------------------------------------
    private static final String DELETED = "\u0000__DELETED__\u0000";

    // -----------------------------------------------------------------------
    // State
    // -----------------------------------------------------------------------
    /** The committed, ground-truth store. */
    private final Map<String, String> store = new HashMap<>();

    /**
     * Stack of in-progress transaction layers.
     * Each layer records only the keys written (or tombstoned) within that
     * transaction. The top of the stack is the "most recent" transaction.
     */
    private final Deque<Map<String, String>> txnStack = new ArrayDeque<>();

    // -----------------------------------------------------------------------
    // Core KV operations
    // -----------------------------------------------------------------------

    /**
     * Set {@code key} to {@code value}.
     * Writes to the active transaction layer if one is open; otherwise writes
     * directly to the committed store.
     */
    public void set(String key, String value) {
        if (key == null) throw new IllegalArgumentException("key must not be null");
        if (value == null) throw new IllegalArgumentException("value must not be null");
        currentLayer().put(key, value);
    }

    /**
     * Return the value associated with {@code key}, or {@link Optional#empty()}
     * if the key does not exist or has been deleted.
     *
     * <p>Reads are resolved newest-first through the transaction stack, then
     * fall back to the committed store.
     */
    public Optional<String> get(String key) {
        if (key == null) throw new IllegalArgumentException("key must not be null");

        // Walk the stack from newest to oldest.
        for (Map<String, String> layer : txnStack) {
            if (layer.containsKey(key)) {
                String val = layer.get(key);
                return DELETED.equals(val) ? Optional.empty() : Optional.of(val);
            }
        }
        return Optional.ofNullable(store.get(key));
    }

    /**
     * Delete {@code key}.
     * Inside a transaction a tombstone is written so the deletion is visible
     * within the transaction but can be rolled back. Outside a transaction the
     * key is removed immediately.
     */
    public void delete(String key) {
        if (key == null) throw new IllegalArgumentException("key must not be null");
        if (txnStack.isEmpty()) {
            store.remove(key);
        } else {
            txnStack.peek().put(key, DELETED);
        }
    }

    // -----------------------------------------------------------------------
    // Transaction control
    // -----------------------------------------------------------------------

    /**
     * Begin a new transaction.
     * Multiple calls create nested transactions, each with its own isolated
     * write layer.
     */
    public void begin() {
        txnStack.push(new HashMap<>());
    }

    /**
     * Commit the innermost transaction.
     *
     * <p>Merges the current layer's changes into the parent layer (if nested),
     * or applies them to the committed store (if this is the outermost
     * transaction). Tombstones cause actual key removal when landing in the
     * committed store.
     *
     * @throws IllegalStateException if no transaction is currently open
     */
    public void commit() {
        if (txnStack.isEmpty()) {
            throw new IllegalStateException("commit() called with no active transaction");
        }

        Map<String, String> layer = txnStack.pop();

        if (!txnStack.isEmpty()) {
            // Merge into the parent transaction layer (propagate tombstones as-is).
            txnStack.peek().putAll(layer);
        } else {
            // Outermost commit — apply to the real store.
            for (Map.Entry<String, String> entry : layer.entrySet()) {
                if (DELETED.equals(entry.getValue())) {
                    store.remove(entry.getKey());
                } else {
                    store.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    /**
     * Roll back the innermost transaction, discarding all changes since the
     * matching {@link #begin()}.
     *
     * @throws IllegalStateException if no transaction is currently open
     */
    public void rollback() {
        if (txnStack.isEmpty()) {
            throw new IllegalStateException("rollback() called with no active transaction");
        }
        txnStack.pop();
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** @return true if at least one transaction is currently open. */
    public boolean inTransaction() {
        return !txnStack.isEmpty();
    }

    /** Writes to the correct target (top transaction layer or committed store). */
    private Map<String, String> currentLayer() {
        return txnStack.isEmpty() ? store : txnStack.peek();
    }

    @Override
    public String toString() {
        return "KVStore{store=" + store + ", openTransactions=" + txnStack.size() + "}";
    }

    // -----------------------------------------------------------------------
    // Tests
    // -----------------------------------------------------------------------

    public static void main(String[] args) {
        int[] counts = {0, 0}; // [passed, failed]

        System.out.println("── Basic operations ─────────────────────────────────────────");
        {
            KVStore db = new KVStore();
            db.set("x", "10");
            assertEqual("get existing key",      db.get("x"),   Optional.of("10"),    counts);
            assertEqual("get missing key",        db.get("z"),   Optional.empty(),     counts);
            db.delete("x");
            assertEqual("get deleted key",        db.get("x"),   Optional.empty(),     counts);
        }

        System.out.println("\n── Transaction: commit ──────────────────────────────────────");
        {
            KVStore db = new KVStore();
            db.set("a", "1");
            db.begin();
            db.set("a", "100");
            db.set("b", "200");
            assertEqual("read inside txn",        db.get("a"),   Optional.of("100"),   counts);
            db.commit();
            assertEqual("value after commit",     db.get("a"),   Optional.of("100"),   counts);
            assertEqual("new key after commit",   db.get("b"),   Optional.of("200"),   counts);
        }

        System.out.println("\n── Transaction: rollback ────────────────────────────────────");
        {
            KVStore db = new KVStore();
            db.set("a", "1");
            db.begin();
            db.set("a", "999");
            db.set("b", "888");
            assertEqual("read inside txn",        db.get("a"),   Optional.of("999"),   counts);
            db.rollback();
            assertEqual("value restored",         db.get("a"),   Optional.of("1"),     counts);
            assertEqual("new key gone",           db.get("b"),   Optional.empty(),     counts);
        }

        System.out.println("\n── Transaction: delete + rollback ───────────────────────────");
        {
            KVStore db = new KVStore();
            db.set("k", "42");
            db.begin();
            db.delete("k");
            assertEqual("deleted inside txn",     db.get("k"),   Optional.empty(),     counts);
            db.rollback();
            assertEqual("key restored",           db.get("k"),   Optional.of("42"),    counts);
        }

        System.out.println("\n── Transaction: delete + commit ─────────────────────────────");
        {
            KVStore db = new KVStore();
            db.set("k", "42");
            db.begin();
            db.delete("k");
            db.commit();
            assertEqual("key gone after commit",  db.get("k"),   Optional.empty(),     counts);
        }

        System.out.println("\n── Nested transactions ──────────────────────────────────────");
        {
            KVStore db = new KVStore();
            db.set("x", "1");
            db.begin();           // outer
            db.set("x", "2");
            db.begin();           // inner
            db.set("x", "3");
            assertEqual("inner sees x=3",         db.get("x"),   Optional.of("3"),     counts);
            db.rollback();        // discard inner
            assertEqual("outer sees x=2",         db.get("x"),   Optional.of("2"),     counts);
            db.commit();          // commit outer
            assertEqual("store has x=2",          db.get("x"),   Optional.of("2"),     counts);
        }

        System.out.println("\n── Nested: inner commit, outer rollback ─────────────────────");
        {
            KVStore db = new KVStore();
            db.set("y", "0");
            db.begin();           // outer
            db.set("y", "10");
            db.begin();           // inner
            db.set("y", "20");
            db.commit();          // inner commit → merged into outer layer
            assertEqual("after inner commit",     db.get("y"),   Optional.of("20"),    counts);
            db.rollback();        // outer rollback → everything discarded
            assertEqual("after outer rollback",   db.get("y"),   Optional.of("0"),     counts);
        }

        System.out.println("\n── Error handling ───────────────────────────────────────────");
        {
            KVStore db = new KVStore();
            assertThrows("commit with no txn",    IllegalStateException.class, db::commit,   counts);
            assertThrows("rollback with no txn",  IllegalStateException.class, db::rollback, counts);
        }

        System.out.println("\n" + "=".repeat(54));
        System.out.printf("  %d passed, %d failed%n", counts[0], counts[1]);
        System.exit(counts[1] == 0 ? 0 : 1);
    }

    // -----------------------------------------------------------------------
    // Test helpers
    // -----------------------------------------------------------------------

    private static <T> void assertEqual(String label, T got, T expected, int[] counts) {
        if (java.util.Objects.equals(got, expected)) {
            System.out.println("  ✓  " + label);
            counts[0]++;
        } else {
            System.out.println("  ✗  " + label + "  →  expected " + expected + ", got " + got);
            counts[1]++;
        }
    }

    @FunctionalInterface
    interface ThrowingRunnable { void run() throws Exception; }

    private static void assertThrows(String label, Class<? extends Exception> exType,
                                     ThrowingRunnable fn, int[] counts) {
        try {
            fn.run();
            System.out.println("  ✗  " + label + "  →  expected " + exType.getSimpleName()
                    + ", got no exception");
            counts[1]++;
        } catch (Exception e) {
            if (exType.isInstance(e)) {
                System.out.println("  ✓  " + label);
                counts[0]++;
            } else {
                System.out.println("  ✗  " + label + "  →  expected " + exType.getSimpleName()
                        + ", got " + e.getClass().getSimpleName());
                counts[1]++;
            }
        }
    }
}
