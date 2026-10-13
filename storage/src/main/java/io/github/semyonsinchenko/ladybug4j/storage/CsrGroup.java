package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A CSR group: the durable chunking unit of the compressed sparse-row relationship storage.
 *
 * <p>Native counterpart: the CSR structures below {@code src/include/storage/table} (rel tables and
 * their chunked CSR groups). Packed neighbor expansion over CSR remains first-class; no flattening
 * path exists.
 */
public interface CsrGroup {}
