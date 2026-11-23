package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * How bounded {@code MemorySegment} views are scoped for one execution. Chosen once per {@link
 * MemoryGovernor}; never a global or system-property switch.
 *
 * <p>Every mode guarantees that no segment reads released memory: the segment scope always closes
 * before the last Arrow reference that keeps the bytes alive is dropped. The modes differ in what a
 * segment saved past its own lease's close observes while other authority keeps the allocation
 * alive, and in how many arenas an execution opens and closes (a shared-arena close is a handshake
 * with every JVM thread).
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
   * Ignores execution regions.
   */
  CHECKED_LEASE,

  /**
   * One shared arena per execution: allocations become slices of {@link ExecutionRegion} chunks
   * scoped to it, and the arena closes once, when the execution ends, before the chunks are freed.
   * A closed member's bytes stay reserved and are never handed out again until then. Allocations
   * the region excludes ({@link RegionFallback}) get an arena per owner, as in {@link #OWNER}. For
   * execution governors only: no region member may outlive its execution.
   */
  EXECUTION_REGION,

  /**
   * One shared arena per epoch of a client-result stream: allocations become slices of {@link
   * ResultStreamRegion} chunks, a member's close marks its slice closed, and an epoch's arena
   * closes once, when the stream's governor closes or, for an epoch retired at the retention cap,
   * when its last member is released, before its chunks are freed. Members can be published to
   * Arrow exports. Requests at or above the retention cap and chunks over the limit get an arena
   * per owner ({@link RegionFallback}). For client-result governors only.
   */
  RESULT_STREAM_REGION
}
