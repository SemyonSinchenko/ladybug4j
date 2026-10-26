package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * How bounded {@code MemorySegment} views are scoped for one execution. Chosen once per {@link
 * MemoryGovernor}; never a global or system-property switch.
 *
 * <p>Both modes guarantee that no segment reads released memory: the segment scope always closes
 * before the last Arrow reference that keeps the bytes alive is dropped. They differ only in what a
 * segment saved past its own lease's close observes while other authority keeps the allocation
 * alive.
 */
public enum SegmentLifetimeMode {
  /**
   * One shared arena per owner, created at allocation or adoption and closed at physical release.
   * Lease creation and close create or close no arena. Using a segment after its own lease closed
   * is a contract violation this mode does not detect while other authority remains.
   */
  OWNER,

  /**
   * One arena per lease, closed when the lease closes, so a segment used after its lease closed
   * fails immediately. Costs one arena creation and close per lease; meant for tests and debugging.
   */
  CHECKED_LEASE
}
