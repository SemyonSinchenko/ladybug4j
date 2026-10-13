package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * Graph path contract: a path over graph entries.
 *
 * <p>Native counterpart: the path surface of {@code src/include/graph}. Path representation and
 * expansion semantics arrive with later stages; until then this is a name-level contract only.
 *
 * <p>Lifetime: a materialized path value belongs to one chunk's row/factorization domain ({@code
 * BATCH_LOCAL}).
 */
public interface GraphPath {}
