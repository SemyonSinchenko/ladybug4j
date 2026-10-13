package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * Graph entry contract: a node or relationship entry of the graph layer.
 *
 * <p>Native counterpart: {@code src/include/graph/graph_entry.h}. Entry decoding and identity
 * semantics arrive with later stages; until then this is a name-level contract only.
 *
 * <p>Lifetime: a projected graph entry is immutable plan metadata ({@code IMMUTABLE_PLAN}).
 */
public interface GraphEntry {}
