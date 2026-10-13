package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * The pinned {@code v0.21.1} native geometry constants (generated {@code system_config.h} values of
 * the release build): 4096-byte pages, 2048-slot vectors, and 131072-page node groups. They are
 * facts of the pinned build configuration, not configurable Java settings; format validation
 * rejects files whose geometry disagrees with them.
 *
 * <p>Lifetime: immutable configuration ({@code IMMUTABLE_PLAN}).
 */
public final class SystemConfig {

  /** Native {@code LBUG_PAGE_SIZE}: {@code 1 << LBUG_PAGE_SIZE_LOG2} with default log2 12. */
  public static final int PAGE_SIZE = 4096;

  /** Native {@code DEFAULT_VECTOR_CAPACITY}: {@code 1 << LBUG_VECTOR_CAPACITY_LOG2}, log2 11. */
  public static final int DEFAULT_VECTOR_CAPACITY = 2048;

  /** Native node-group size: {@code 1 << LBUG_NODE_GROUP_SIZE_LOG2}, log2 17. */
  public static final int NODE_GROUP_SIZE = 131072;

  private SystemConfig() {}
}
