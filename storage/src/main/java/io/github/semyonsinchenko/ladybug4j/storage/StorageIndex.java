package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A durable index: hash and ART structures over table keys.
 *
 * <p>Native counterpart: {@code src/include/storage/index}. Consuming native index layouts
 * (F2-HASH, F2-ART) and rebuilt indexes (I0) are later-stage capabilities; the initial
 * implementation is read-only, so no index build or mutation path exists.
 */
public interface StorageIndex {}
