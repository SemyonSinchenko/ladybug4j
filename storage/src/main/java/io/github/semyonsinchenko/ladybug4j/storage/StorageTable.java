package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A stored table: the durable unit holding node or relationship column data.
 *
 * <p>Native counterpart: {@code src/include/storage/table/table.h}. Table state is durable and
 * file-backed; the initial implementation is read-only, so no table mutation path exists.
 */
public interface StorageTable {}
