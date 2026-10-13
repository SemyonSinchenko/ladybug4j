package io.github.semyonsinchenko.ladybug4j.transaction;

/**
 * The read snapshot contract: a consistent read view of committed database state.
 *
 * <p>Native counterpart: {@code src/include/transaction} (snapshot/MVCC state). Snapshot state is
 * execution-global: it lives for one execution or session and is shared across its workers.
 */
public interface Snapshot {}
