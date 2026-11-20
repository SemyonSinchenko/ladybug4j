package io.github.semyonsinchenko.ladybug4j.benchmark;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One load-mode worker JVM (change 104.7, design D3): opens the database once, executes every query
 * once on this thread as its reference, then runs {@code clients} threads, each with its own
 * connection, prepared statements, and drain, in the {@link ClientOrder} of its index. A client
 * drains and checks every result; executions that start after the warm-up and end before the
 * measurement time is over are measured. A query that is unsupported in the reference pass is
 * reported as such and skipped by the clients.
 *
 * <p>Lifetime: one instance per {@link #run}; it owns the database and the threads it starts, and
 * returns only after every client stopped or the join timeout passed.
 */
final class LoadWorker {

  /**
   * How long clients may take to prepare, and to stop after the measurement time; from the harness
   * configuration.
   */
  static final long JOIN_TIMEOUT_NANOS =
      HarnessConfig.millis("runner.load.joinTimeoutMillis").toNanos();

  /**
   * The length of one throughput window of the measurement (change 124.10, design D4); from the
   * harness configuration.
   */
  static final long WINDOW_NANOS =
      HarnessConfig.millis("runner.load.throughputWindowMillis").toNanos();

  private static final com.sun.management.OperatingSystemMXBean OS =
      (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

  private final LoadSpec spec;
  private final BenchmarkWorker.RowCountFilter rowCountFilter;
  private final int queries;
  private final Map<String, Object>[] entries;
  private final long[] referenceRows;
  private final long[] referenceUnordered;
  private final boolean[] runnable;
  private final AtomicReference<String> mismatch = new AtomicReference<>();
  private final AtomicReference<Throwable> failure = new AtomicReference<>();
  private volatile boolean stop;
  private long measureStart;
  private long measureEnd;

  @SuppressWarnings("unchecked")
  private LoadWorker(LoadSpec spec, BenchmarkWorker.RowCountFilter rowCountFilter) {
    this.spec = spec;
    this.rowCountFilter = rowCountFilter;
    this.queries = spec.names().size();
    this.entries = new Map[queries];
    this.referenceRows = new long[queries];
    this.referenceUnordered = new long[queries];
    this.runnable = new boolean[queries];
  }

  /** Runs {@code spec} in this JVM and returns its run entry. */
  static Map<String, Object> run(LoadSpec spec) {
    return run(spec, (execution, rows) -> rows);
  }

  /** {@link #run} with {@code rowCountFilter} applied to every client execution; for tests. */
  static Map<String, Object> run(LoadSpec spec, BenchmarkWorker.RowCountFilter rowCountFilter) {
    return new LoadWorker(spec, rowCountFilter).measure();
  }

  private Map<String, Object> measure() {
    Map<String, Object> run = new LinkedHashMap<>();
    run.put("mode", WorkerSpec.modeName(spec.mode()));
    run.put("status", "ok");
    run.put("diagnosticId", null);
    run.put("message", null);
    run.put("measuredExecutions", null);
    run.put("executionsPerSecond", null);
    run.put("processCpuNanos", null);
    run.put("peakRssBytes", null);
    run.put("verificationNanos", null);
    run.put("windows", null);
    run.put("queries", null);
    try (Database database = Database.open(spec.database(), options())) {
      reference(database);
      boolean any = false;
      for (boolean query : runnable) {
        any |= query;
      }
      if (!any) {
        run.put("status", "failed");
        run.put("message", "no query of the file runs in this engine");
      } else {
        measureClients(database, run);
      }
    }
    List<Object> queryEntries = new ArrayList<>(Arrays.asList(entries));
    run.put("queries", queryEntries);
    return run;
  }

  private DatabaseOptions options() {
    return BenchmarkWorker.databaseOptions(
        spec.mode(),
        spec.threads(),
        spec.oneWorkerPerPipeline(),
        spec.executionRegion(),
        spec.memoryBudgetBytes(),
        spec.queryMemoryLimitBytes(),
        spec.engineOptions());
  }

  /** Executes every query once on this thread; its result is the clients' reference. */
  private void reference(Database database) {
    try (Connection connection = database.connect();
        ResultDrain drain = new ResultDrain()) {
      for (int q = 0; q < queries; q++) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", spec.names().get(q));
        entry.put("status", "ok");
        entry.put("diagnosticId", null);
        entry.put("message", null);
        entry.put("rows", null);
        entry.put("unorderedChecksum", null);
        entry.put("measuredExecutions", null);
        entry.put("executionsPerSecond", null);
        entry.put("latency", null);
        entries[q] = entry;
        try {
          PreparedStatement statement =
              connection.prepare(
                  spec.cyphers().get(q), BenchmarkParameters.values(spec.parameters().get(q)));
          drain.drain(connection.execute(statement), database);
          referenceRows[q] = drain.rows();
          referenceUnordered[q] = drain.unordered();
          runnable[q] = true;
          entry.put("rows", drain.rows());
          entry.put("unorderedChecksum", ResultChecksum.hex(drain.unordered()));
        } catch (RuntimeException failed) {
          UnsupportedFeatureException unsupported = BenchmarkWorker.unsupported(failed);
          entry.put("status", unsupported != null ? "unsupported" : "failed");
          entry.put("diagnosticId", unsupported != null ? unsupported.diagnosticId() : null);
          entry.put(
              "message", failed.getMessage() == null ? failed.toString() : failed.getMessage());
        }
      }
    }
  }

  private void measureClients(Database database, Map<String, Object> run) {
    int clients = spec.clients();
    Client[] workers = new Client[clients];
    Thread[] threads = new Thread[clients];
    CountDownLatch prepared = new CountDownLatch(clients);
    CountDownLatch go = new CountDownLatch(1);
    for (int c = 0; c < clients; c++) {
      workers[c] = new Client(database, c, prepared, go);
      threads[c] = new Thread(workers[c], "load-client-" + c);
      threads[c].start();
    }
    boolean ready;
    try {
      ready = prepared.await(JOIN_TIMEOUT_NANOS, TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      ready = false;
    }
    long start = System.nanoTime();
    measureStart = start + spec.warmup().toNanos();
    measureEnd = measureStart + spec.measure().toNanos();
    if (!ready) {
      failure.compareAndSet(
          null,
          new IllegalStateException(
              "clients did not prepare in "
                  + TimeUnit.NANOSECONDS.toSeconds(JOIN_TIMEOUT_NANOS)
                  + " s"));
      stop = true;
    }
    go.countDown();
    long cpuStart = sleepUntil(measureStart) ? OS.getProcessCpuTime() : -1;
    long cpuEnd = sleepUntil(measureEnd) ? OS.getProcessCpuTime() : -1;
    boolean stopped = join(threads, measureEnd + JOIN_TIMEOUT_NANOS);
    if (!stopped) {
      stop = true;
      run.put("status", "timeout");
      run.put(
          "message",
          "the clients did not stop within "
              + TimeUnit.NANOSECONDS.toSeconds(JOIN_TIMEOUT_NANOS)
              + " s after the measurement time");
      return;
    }
    Throwable failed = failure.get();
    if (failed != null) {
      UnsupportedFeatureException unsupported = BenchmarkWorker.unsupported(failed);
      run.put("status", unsupported != null ? "unsupported" : "failed");
      run.put("diagnosticId", unsupported != null ? unsupported.diagnosticId() : null);
      run.put("message", failed.getMessage() == null ? failed.toString() : failed.getMessage());
      return;
    }
    if (mismatch.get() != null) {
      run.put("status", "mismatch");
      run.put("message", mismatch.get());
      return;
    }
    double seconds = spec.measure().toNanos() / 1e9;
    long total = 0;
    for (int q = 0; q < queries; q++) {
      if (!runnable[q]) {
        continue;
      }
      int count = 0;
      for (Client client : workers) {
        count += client.counts[q];
      }
      long[] all = new long[count];
      int at = 0;
      for (Client client : workers) {
        System.arraycopy(client.latencies[q], 0, all, at, client.counts[q]);
        at += client.counts[q];
      }
      Arrays.sort(all);
      total += count;
      entries[q].put("measuredExecutions", count);
      entries[q].put("executionsPerSecond", count / seconds);
      entries[q].put("latency", latency(all));
    }
    run.put("measuredExecutions", total);
    run.put("executionsPerSecond", total / seconds);
    run.put("processCpuNanos", cpuStart < 0 || cpuEnd < 0 ? null : cpuEnd - cpuStart);
    run.put("peakRssBytes", BenchmarkWorker.peakRssBytes());
    long[] windowCounts = new long[windowCount(spec.measure().toNanos())];
    for (Client client : workers) {
      for (int w = 0; w < windowCounts.length; w++) {
        windowCounts[w] += client.windows[w];
      }
    }
    run.put("windows", windows(windowCounts, spec.measure().toNanos()));
  }

  /**
   * The number of throughput windows of a measurement {@code measureNanos} long; the last may be
   * short.
   */
  static int windowCount(long measureNanos) {
    return (int) Math.max(1, (measureNanos + WINDOW_NANOS - 1) / WINDOW_NANOS);
  }

  /**
   * One entry per window: {@code startNanos} from the start of the measurement, its length {@code
   * nanos}, the measured {@code executions} that ended in it, and {@code executionsPerSecond}.
   */
  static List<Object> windows(long[] counts, long measureNanos) {
    List<Object> windows = new ArrayList<>();
    for (int w = 0; w < counts.length; w++) {
      long start = w * WINDOW_NANOS;
      long length = Math.min(WINDOW_NANOS, measureNanos - start);
      Map<String, Object> window = new LinkedHashMap<>();
      window.put("startNanos", start);
      window.put("nanos", length);
      window.put("executions", counts[w]);
      window.put("executionsPerSecond", length <= 0 ? null : counts[w] / (length / 1e9));
      windows.add(window);
    }
    return windows;
  }

  /** Median, nearest-rank p95, p99 and p99.9, and maximum of {@code sorted}, in nanoseconds. */
  static Map<String, Object> latency(long[] sorted) {
    Map<String, Object> latency = new LinkedHashMap<>();
    int n = sorted.length;
    if (n == 0) {
      latency.put("medianNanos", null);
      latency.put("p95Nanos", null);
      latency.put("p99Nanos", null);
      latency.put("p999Nanos", null);
      latency.put("maxNanos", null);
      return latency;
    }
    latency.put(
        "medianNanos",
        (n & 1) == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] / 2.0 + sorted[n / 2] / 2.0));
    latency.put("p95Nanos", sorted[(int) Math.ceil(0.95 * n) - 1]);
    latency.put("p99Nanos", sorted[(int) Math.ceil(0.99 * n) - 1]);
    latency.put("p999Nanos", sorted[(int) Math.ceil(0.999 * n) - 1]);
    latency.put("maxNanos", sorted[n - 1]);
    return latency;
  }

  /** Sleeps until {@code deadline}; returns false when interrupted, with the flag restored. */
  private static boolean sleepUntil(long deadline) {
    long left;
    while ((left = deadline - System.nanoTime()) > 0) {
      try {
        TimeUnit.NANOSECONDS.sleep(Math.min(left, TimeUnit.MILLISECONDS.toNanos(100)));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return true;
  }

  /** Joins every thread until {@code deadline}; returns whether all ended. */
  private static boolean join(Thread[] threads, long deadline) {
    for (Thread thread : threads) {
      long left = deadline - System.nanoTime();
      try {
        if (left <= 0 || !thread.join(Duration.ofNanos(left))) {
          return false;
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return true;
  }

  /** One client: its connection, statements, drain, order, and measured latencies per query. */
  private final class Client implements Runnable {

    private final Database database;
    private final int index;
    private final CountDownLatch prepared;
    private final CountDownLatch go;
    final long[][] latencies = new long[queries][];
    final int[] counts = new int[queries];
    final long[] windows = new long[windowCount(spec.measure().toNanos())];
    private int executions;
    private boolean counted;

    Client(Database database, int index, CountDownLatch prepared, CountDownLatch go) {
      this.database = database;
      this.index = index;
      this.prepared = prepared;
      this.go = go;
      for (int q = 0; q < queries; q++) {
        latencies[q] = new long[64];
      }
    }

    @Override
    public void run() {
      try (Connection connection = database.connect();
          ResultDrain drain = new ResultDrain()) {
        PreparedStatement[] statements = new PreparedStatement[queries];
        for (int q = 0; q < queries; q++) {
          if (runnable[q]) {
            statements[q] =
                connection.prepare(
                    spec.cyphers().get(q), BenchmarkParameters.values(spec.parameters().get(q)));
          }
        }
        counted = true;
        prepared.countDown();
        if (!go.await(JOIN_TIMEOUT_NANOS, TimeUnit.NANOSECONDS)) {
          return;
        }
        ClientOrder order = new ClientOrder(spec.seed(), index, queries);
        while (!stop) {
          int q = order.next();
          if (!runnable[q]) {
            continue;
          }
          long started = System.nanoTime();
          drain.drain(connection.execute(statements[q]), database);
          long ended = System.nanoTime();
          long rows = rowCountFilter.rows(executions++, drain.rows());
          if (rows != referenceRows[q] || drain.unordered() != referenceUnordered[q]) {
            mismatch.compareAndSet(
                null,
                "client "
                    + index
                    + " got "
                    + rows
                    + " rows with order-insensitive checksum "
                    + ResultChecksum.hex(drain.unordered())
                    + " for "
                    + spec.names().get(q)
                    + "; its reference has "
                    + referenceRows[q]
                    + " rows with "
                    + ResultChecksum.hex(referenceUnordered[q]));
            stop = true;
            return;
          }
          if (started >= measureStart && ended <= measureEnd) {
            if (counts[q] == latencies[q].length) {
              latencies[q] = Arrays.copyOf(latencies[q], counts[q] * 2);
            }
            latencies[q][counts[q]++] = ended - started;
            windows[(int) Math.min(windows.length - 1, (ended - measureStart) / WINDOW_NANOS)]++;
          }
          if (ended >= measureEnd) {
            return;
          }
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (RuntimeException | Error failed) {
        failure.compareAndSet(null, failed);
        stop = true;
      } finally {
        if (!counted) {
          prepared.countDown();
        }
      }
    }
  }
}
