package io.github.semyonsinchenko.ladybug4j.storage.spi;

/**
 * One read of a provider's storage: the token every scan, degree and count helper, and index lookup
 * receives, so a provider can prove that its consistency checks ran once for the read and need not
 * repeat them per call. It is not an MVCC snapshot: storage is read-only.
 *
 * <p>Lifetime: one execution or one open-time read ({@code EXECUTION_GLOBAL}); released by the
 * engine when the read ends. Holds no lease, buffer, or handle the engine sees.
 */
public interface ReadSnapshot {

  /** The provider's sequence number of this read, starting at one; for diagnostics. */
  long sequence();

  /**
   * Whether this read holds a provider lock that keeps its storage unchanged until {@link
   * #release()}, so later {@link #requireUnchanged()} calls only check for staleness.
   */
  default boolean exclusive() {
    return false;
  }

  /**
   * Checks that the storage did not change since this read started; readers that build durable
   * state from many reads, such as a rebuilt index, call it after their last read.
   *
   * @throws RuntimeException the provider's changed-storage failure
   */
  default void requireUnchanged() {}

  /** Ends the read and releases what it holds; idempotent. */
  default void release() {}
}
