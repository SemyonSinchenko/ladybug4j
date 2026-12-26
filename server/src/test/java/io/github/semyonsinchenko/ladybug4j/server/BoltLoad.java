package io.github.semyonsinchenko.ladybug4j.server;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.exceptions.Neo4jException;

/**
 * A multi-client load driver for a running Bolt server, through the official Java driver: for each
 * client count, that many threads each run the query in a loop on their own session for a warm-up
 * and then a measured period, reading every record. Prints one tab-separated line per client count:
 * clients, completed queries, failed queries, queries per second, rows per second, and the p50,
 * p99 and maximum latency in milliseconds. Run with {@code make server-load}.
 *
 * <p>Arguments: {@code uri query clients seconds [warmupSeconds] [user password]}; {@code clients}
 * is a comma-separated list such as {@code 1,4,16,64}.
 */
public final class BoltLoad {

  private BoltLoad() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 4) {
      System.err.println(
          "usage: BoltLoad <uri> <query> <clients,...> <seconds> [warmupSeconds] [user password]");
      System.exit(2);
    }
    String uri = args[0];
    String query = args[1];
    int[] clientCounts = Arrays.stream(args[2].split(",")).mapToInt(Integer::parseInt).toArray();
    Duration measured = Duration.ofSeconds(Long.parseLong(args[3]));
    Duration warmup = Duration.ofSeconds(args.length > 4 ? Long.parseLong(args[4]) : 5);
    AuthToken auth = args.length > 6 ? AuthTokens.basic(args[5], args[6]) : AuthTokens.none();
    int maxClients = Arrays.stream(clientCounts).max().orElse(1);
    Config config =
        Config.builder()
            .withMaxConnectionPoolSize(maxClients)
            .withConnectionAcquisitionTimeout(60, TimeUnit.SECONDS)
            .build();
    System.out.println("clients\tqueries\tfailed\tqps\trows_per_s\tp50_ms\tp99_ms\tmax_ms");
    try (Driver driver = GraphDatabase.driver(uri, auth, config)) {
      driver.verifyConnectivity();
      for (int clients : clientCounts) {
        run(driver, query, clients, warmup);
        Result result = run(driver, query, clients, measured);
        System.out.println(result.line(clients, measured));
      }
    }
  }

  /** The merged measurements of one period. */
  private record Result(long[] latencies, int count, long failed, long rows) {
    String line(int clients, Duration period) {
      long[] sorted = Arrays.copyOf(latencies, count);
      Arrays.sort(sorted);
      double seconds = period.toNanos() / 1e9;
      return String.format(
          Locale.ROOT,
          "%d\t%d\t%d\t%.1f\t%.0f\t%.2f\t%.2f\t%.2f",
          clients,
          count,
          failed,
          count / seconds,
          rows / seconds,
          percentile(sorted, 0.50),
          percentile(sorted, 0.99),
          count == 0 ? 0.0 : sorted[count - 1] / 1e6);
    }

    private static double percentile(long[] sorted, double fraction) {
      if (sorted.length == 0) {
        return 0.0;
      }
      int index = (int) Math.min(sorted.length - 1, Math.ceil(fraction * sorted.length) - 1);
      return sorted[Math.max(0, index)] / 1e6;
    }
  }

  /** One client's measurements; only its thread writes them until the latch is passed. */
  private static final class Client {
    long[] latencies = new long[1024];
    int count;
    long failed;
    long rows;

    void record(long nanos, long rowCount) {
      if (count == latencies.length) {
        latencies = Arrays.copyOf(latencies, count * 2);
      }
      latencies[count++] = nanos;
      rows += rowCount;
    }
  }

  private static Result run(Driver driver, String query, int clients, Duration period)
      throws InterruptedException {
    AtomicBoolean stop = new AtomicBoolean();
    CountDownLatch done = new CountDownLatch(clients);
    List<Client> results = new ArrayList<>();
    for (int c = 0; c < clients; c++) {
      Client client = new Client();
      results.add(client);
      Thread.ofPlatform()
          .name("bolt-load-" + c)
          .daemon()
          .start(
              () -> {
                try (Session session = driver.session()) {
                  while (!stop.get()) {
                    long start = System.nanoTime();
                    try {
                      long rows = session.run(query).list().size();
                      client.record(System.nanoTime() - start, rows);
                    } catch (Neo4jException failure) {
                      client.failed++;
                    }
                  }
                } finally {
                  done.countDown();
                }
              });
    }
    Thread.sleep(period.toMillis());
    stop.set(true);
    if (!done.await(120, TimeUnit.SECONDS)) {
      throw new IllegalStateException("load clients did not stop within 120 s");
    }
    int total = 0;
    long failed = 0;
    long rows = 0;
    for (Client client : results) {
      total += client.count;
      failed += client.failed;
      rows += client.rows;
    }
    long[] merged = new long[total];
    int at = 0;
    for (Client client : results) {
      System.arraycopy(client.latencies, 0, merged, at, client.count);
      at += client.count;
    }
    return new Result(merged, total, failed, rows);
  }
}
