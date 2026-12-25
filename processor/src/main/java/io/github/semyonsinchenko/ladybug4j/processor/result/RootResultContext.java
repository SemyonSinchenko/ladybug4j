package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultContext;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultLease;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The engine's {@link ResultContext} of one root-collector worker: the public columns and memory,
 * plus the layouts, holder and worker governor the built-in Arrow format needs.
 *
 * <p>Lifetime: one worker of one execution; leases it hands out may outlive it.
 */
final class RootResultContext implements ResultContext {

  private final List<String> names;
  private final List<LogicalType> types;
  private final List<VectorLayout> layouts;
  private final ResultHolder results;
  private final MemoryGovernor workerGovernor;
  private final int vectorCapacity;

  RootResultContext(
      List<String> names,
      List<LogicalType> types,
      List<VectorLayout> layouts,
      ResultHolder results,
      MemoryGovernor workerGovernor,
      int vectorCapacity) {
    this.names = names;
    this.types = types;
    this.layouts = layouts;
    this.results = results;
    this.workerGovernor = workerGovernor;
    this.vectorCapacity = vectorCapacity;
  }

  @Override
  public List<String> columnNames() {
    return names;
  }

  @Override
  public List<LogicalType> columnTypes() {
    return types;
  }

  @Override
  public int vectorCapacity() {
    return vectorCapacity;
  }

  /**
   * Reserves {@code bytes} under the result holder's governor, the one result batches reserve
   * under, and takes a holder token, so the result's memory stays open until the lease closes.
   */
  @Override
  public ResultLease lease(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative lease: " + bytes);
    }
    results.acquire();
    try {
      results.governor().reserve(bytes);
    } catch (RuntimeException | Error failure) {
      try {
        results.release();
      } catch (RuntimeException releaseFailure) {
        failure.addSuppressed(releaseFailure);
      }
      throw failure;
    }
    results.governor().commitReservation(bytes);
    return new Lease(results, bytes);
  }

  List<VectorLayout> layouts() {
    return layouts;
  }

  ResultHolder results() {
    return results;
  }

  MemoryGovernor workerGovernor() {
    return workerGovernor;
  }

  private static final class Lease implements ResultLease {

    private final ResultHolder results;
    private final long bytes;
    private final AtomicBoolean closed = new AtomicBoolean();

    Lease(ResultHolder results, long bytes) {
      this.results = results;
      this.bytes = bytes;
    }

    @Override
    public long bytes() {
      return bytes;
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      try {
        results.governor().releaseAllocation(bytes);
      } finally {
        results.release();
      }
    }
  }
}
