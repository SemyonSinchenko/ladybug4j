package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * The write-ahead log manager contract: the durable writer that appends transaction records during
 * writes ({@code src/include/storage/wal/wal.h}). Writing, checkpoint rotation, and cache clearing
 * stay placeholders; read-only W0 inspection lives in {@link
 * io.github.semyonsinchenko.ladybug4j.storage.wal.WalInspector} and replay in {@link
 * io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer}. Normal database open refuses when
 * pending WAL or shadow artifacts are present and never mutates them.
 */
public interface WriteAheadLog {}
