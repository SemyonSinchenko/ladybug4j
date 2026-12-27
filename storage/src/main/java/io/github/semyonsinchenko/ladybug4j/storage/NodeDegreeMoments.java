package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * First and second moments of the visible degrees of one node table's nodes in several stored
 * relationship directions bound to it: per slot the degree sum, and per slot pair the sum over
 * nodes of the product of the two degrees (a slot with itself gives the sum of squared degrees). A
 * slot is one direction of one relationship group; its degree is summed over the inner tables
 * mapped to it. The products say how a node reached through one direction is weighted in another:
 * the nodes an extension reaches are drawn in proportion to their degree, not uniformly.
 *
 * <p>Computed from CSR headers only (and visibility where a group tracks a hidden row), one pass
 * over every direction in node-group order. Lifetime: immutable values ({@code IMMUTABLE_PLAN});
 * computing them holds no lease, pin, or buffer after return.
 *
 * <p>Sums are doubles: a sum of products of degrees can pass a long.
 */
public final class NodeDegreeMoments {

  /** One stored direction of one inner relationship table bound to the node table. */
  public record Source(RelTable table, RelDirection direction, int slot) {
    public Source {
      Objects.requireNonNull(table, "table");
      Objects.requireNonNull(direction, "direction");
      if (slot < 0) {
        throw new IllegalArgumentException("negative degree slot " + slot);
      }
    }
  }

  private final double[] sums;
  private final double[] products;

  /**
   * @param sums per slot, the sum of the slot's degrees over the node table
   * @param products per slot pair {@code (a, b)} with {@code a <= b}, at {@link #pairIndex}, the
   *     sum over nodes of {@code degree(a) * degree(b)}
   */
  public NodeDegreeMoments(double[] sums, double[] products) {
    int slots = sums.length;
    if (products.length != slots * (slots + 1) / 2) {
      throw new IllegalArgumentException("one product per slot pair is required");
    }
    this.sums = sums.clone();
    this.products = products.clone();
  }

  /** The number of degree slots. */
  public int slots() {
    return sums.length;
  }

  /** The sum of the slot's degrees. */
  public double sum(int slot) {
    return sums[slot];
  }

  /** The sum over nodes of the product of the two slots' degrees, in either order. */
  public double product(int a, int b) {
    return products[pairIndex(Math.min(a, b), Math.max(a, b), sums.length)];
  }

  /** The index of the pair {@code (a, b)}, {@code a <= b}, among {@code slots} slots. */
  static int pairIndex(int a, int b, int slots) {
    return a * slots - a * (a - 1) / 2 + (b - a);
  }

  /**
   * Walks every source's CSR headers in node-group order, aligned by bound node offset. Frames and
   * scratch are reserved from {@code governor} under {@code scope} and released before return, on
   * failure too.
   *
   * @param slots the number of degree slots; every source's slot is below it
   * @throws CancellationException when {@code scope} is closed or the thread is interrupted;
   *     checked before the scans open and once per node group, and nothing is returned
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException for a corrupt CSR
   *     header
   */
  public static NodeDegreeMoments compute(
      List<Source> sources,
      int slots,
      ReadSnapshot snapshot,
      MemoryGovernor governor,
      MemoryScope scope) {
    checkCancelled(scope);
    for (Source source : sources) {
      if (source.slot() >= slots) {
        throw new IllegalArgumentException("degree slot " + source.slot() + " of " + slots);
      }
    }
    double[] sums = new double[slots];
    double[] products = new double[slots * (slots + 1) / 2];
    List<RelTableScanState> states = new ArrayList<>(sources.size());
    try {
      int groups = 0;
      for (Source source : sources) {
        RelTableScanState state =
            source.table().scan(snapshot, source.direction(), List.of(0), governor, scope);
        states.add(state);
        groups = Math.max(groups, state.degreeGroups().size());
      }
      int window = RelTableScanState.DEGREE_WINDOW;
      long[] sourceDegrees = new long[window];
      long[] slotDegrees = new long[slots * window];
      for (int group = 0; group < groups; group++) {
        checkCancelled(scope);
        for (int first = 0; first < NativeFormat.NODE_GROUP_SIZE; first += window) {
          Arrays.fill(slotDegrees, 0L);
          int nodes = 0;
          for (int s = 0; s < sources.size(); s++) {
            RelTableScanState state = states.get(s);
            List<CsrGroup> csrGroups = state.degreeGroups();
            CsrGroup csr = group < csrGroups.size() ? csrGroups.get(group) : null;
            if (csr == null || csr.isEmpty()) {
              continue;
            }
            int read = state.degreeWindow(csr, first, sourceDegrees);
            nodes = Math.max(nodes, read);
            addDegrees(sourceDegrees, read, slotDegrees, sources.get(s).slot() * window);
          }
          if (nodes == 0) {
            break;
          }
          accumulate(slotDegrees, slots, window, nodes, sums, products);
        }
      }
    } finally {
      for (RelTableScanState state : states) {
        state.close();
      }
    }
    return new NodeDegreeMoments(sums, products);
  }

  private static void addDegrees(long[] degrees, int nodes, long[] slotDegrees, int at) {
    for (int k = 0; k < nodes; k++) {
      slotDegrees[at + k] += degrees[k];
    }
  }

  private static void accumulate(
      long[] slotDegrees, int slots, int window, int nodes, double[] sums, double[] products) {
    for (int a = 0; a < slots; a++) {
      int base = a * window;
      for (int b = a; b < slots; b++) {
        int other = b * window;
        double product = 0;
        double sum = 0;
        for (int k = 0; k < nodes; k++) {
          double degree = slotDegrees[base + k];
          product += degree * slotDegrees[other + k];
          sum += degree;
        }
        products[pairIndex(a, b, slots)] += product;
        if (a == b) {
          sums[a] += sum;
        }
      }
    }
  }

  private static void checkCancelled(MemoryScope scope) {
    if (scope.isClosed()) {
      throw new CancellationException("degree moments: statistics scope closed");
    }
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException("degree moments: statistics interrupted");
    }
  }
}
