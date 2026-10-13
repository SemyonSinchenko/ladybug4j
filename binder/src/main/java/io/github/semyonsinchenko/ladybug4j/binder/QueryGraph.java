package io.github.semyonsinchenko.ladybug4j.binder;

/**
 * Query-graph contract: the bound pattern graph of a query.
 *
 * <p>Native counterpart: {@code src/include/binder/query} query and graph structures. Graph
 * construction arrives with a later stage; until then this is a name-level contract only.
 *
 * <p>Lifetime: a query graph is immutable plan state fixed after binding ({@code IMMUTABLE_PLAN}).
 */
public interface QueryGraph {}
