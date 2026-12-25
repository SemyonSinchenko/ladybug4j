package io.github.semyonsinchenko.ladybug4j.storage.transaction;

/**
 * The MVCC versioning contract: committed and working versions of rows.
 *
 * <p>Native counterpart: {@code src/include/transaction}. Committed versions are durable,
 * file-backed state; working versions live for the execution and are shared across its workers.
 */
public interface Mvcc {}
