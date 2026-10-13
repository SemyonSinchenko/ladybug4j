package io.github.semyonsinchenko.ladybug4j.parser;

/**
 * Root contract of every parsed statement.
 *
 * <p>Native counterpart: {@code src/include/parser/statement.h} statement hierarchy. Parsing itself
 * arrives with the stage-11 grammar binding; until then every statement-root path is a placeholder
 * and unsupported categories are rejected through {@link UnsupportedStatements}.
 *
 * <p>Lifetime: a parsed statement is immutable plan input fixed after parsing ({@code
 * IMMUTABLE_PLAN}).
 */
public interface CypherStatement {}
