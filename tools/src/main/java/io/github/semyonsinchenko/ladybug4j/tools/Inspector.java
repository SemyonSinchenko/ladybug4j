package io.github.semyonsinchenko.ladybug4j.tools;

/**
 * Offline database/WAL inspector entry contract.
 *
 * <p>Native counterpart: the native repository-root {@code tools/wal_dump}. Inspection is read-only
 * and never implies recovery: pending WAL and shadow artifacts are refused at open, not replayed.
 *
 * <p>Lifetime: inspector state lives for one inspection session ({@code EXECUTION_GLOBAL}).
 */
public interface Inspector {}
