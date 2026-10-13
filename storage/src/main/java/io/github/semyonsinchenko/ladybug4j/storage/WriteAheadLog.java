package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * The write-ahead log contract: durable transaction records appended during writes.
 *
 * <p>Native counterpart: {@code src/include/storage/wal}. W0 (WAL read, without replay) is a later
 * stage; replay and recovery remain placeholders. Normal database open refuses when pending WAL or
 * shadow artifacts are present and never mutates them.
 */
public interface WriteAheadLog {}
