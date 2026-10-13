package io.github.semyonsinchenko.ladybug4j.main;

/**
 * One session against an opened {@link Database}: query execution, prepared statements, and
 * results.
 *
 * <p>Native counterpart: {@code src/include/main/connection.h}. Read execution arrives with the
 * query stages; write and DDL paths are explicit placeholders ({@link WritePath}, {@link
 * DdlExecution}).
 *
 * <p>Lifetime: connection state lives for one client session and is shared by that session's
 * executions ({@code EXECUTION_GLOBAL}).
 */
public interface Connection extends AutoCloseable {}
