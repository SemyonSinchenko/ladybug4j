package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;

/**
 * A 4 KiB reserve followed by its release on four threads: the pre-change monitor admission
 * (reproduced here as a baseline), the compare-and-set governor, per-worker credit, and per-worker
 * credit under a governor that is a child of a database budget with a query floor of one chunk per
 * thread.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Threads(4)
public class GovernorAdmissionBenchmark {

  private static final long BYTES = 4096;

  /** The original admission: every step serialized on one monitor over two meter gauges. */
  static final class MonitorBudget {
    private final long limit;
    private final MemoryMetrics metrics = new MemoryMetrics();

    MonitorBudget(long limit) {
      this.limit = limit;
    }

    synchronized void reserve(long bytes) {
      long total = metrics.reservedBytes() + metrics.currentBytes() + bytes;
      if (total > limit) {
        throw new MemoryLimitExceededException("denied");
      }
      metrics.reserveBytes(bytes);
    }

    synchronized void abandon(long bytes) {
      metrics.abandonReservation(bytes);
    }
  }

  @State(Scope.Benchmark)
  public static class Shared {
    final MonitorBudget monitor = new MonitorBudget(1L << 40);
    final MemoryGovernor governor = new MemoryGovernor(1L << 40, new MemoryMetrics());
    final MemoryManager manager = new MemoryManager(1L << 40, 1L << 40, Duration.ofSeconds(30));
    final MemoryGovernor managed =
        MemoryGovernor.child(
            manager,
            MemoryPool.EXECUTION,
            "query 1",
            1L << 40,
            4 * Limits.WORKER_CREDIT_CHUNK_BYTES,
            new MemoryMetrics());
  }

  @State(Scope.Thread)
  public static class Worker {
    MemoryScope scope;
    WorkerMemoryCredit credit;
    WorkerMemoryCredit managedCredit;

    @Setup(Level.Trial)
    public void setUp(Shared shared) {
      scope = MemoryScope.create("worker", ScopeRole.WORKER);
      credit = scope.createWorkerCredit(shared.governor);
      managedCredit = scope.createWorkerCredit(shared.managed);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
      scope.close();
    }
  }

  @Benchmark
  public void monitor(Shared shared) {
    shared.monitor.reserve(BYTES);
    shared.monitor.abandon(BYTES);
  }

  @Benchmark
  public void compareAndSet(Shared shared) {
    shared.governor.reserve(BYTES);
    shared.governor.abandonReservation(BYTES);
  }

  @Benchmark
  public void credit(Shared shared, Worker worker) {
    worker.credit.reserve(BYTES);
    shared.governor.abandonReservation(BYTES);
  }

  @Benchmark
  public void managedCredit(Shared shared, Worker worker) {
    worker.managedCredit.reserve(BYTES);
    shared.managed.abandonReservation(BYTES);
  }
}
