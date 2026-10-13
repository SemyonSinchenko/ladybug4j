package io.github.semyonsinchenko.ladybug4j.tools;

/**
 * Interactive shell entry contract.
 *
 * <p>Native counterpart: the native repository-root {@code tools/shell}. The shell is a
 * JVM-specific entry surface over the runtime, never a {@code src/} runtime layer of its own.
 *
 * <p>Lifetime: shell state lives for one interactive session ({@code EXECUTION_GLOBAL}).
 */
public interface Shell {}
