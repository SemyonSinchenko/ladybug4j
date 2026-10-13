package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A node group: the durable chunking unit of node table column data.
 *
 * <p>Native counterpart: {@code src/include/storage/table/node_group.h}. Node groups bound page
 * ranges of compressed column chunks; decoding them is staged work, not stage-02 behavior.
 */
public interface NodeGroup {}
