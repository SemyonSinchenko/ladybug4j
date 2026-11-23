package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * The database-wide count of shared FFM arenas opened and closed, by holder kind ({@link
 * MemoryPool} and holder name without its trailing identifier), {@link ArenaReason}, and owner
 * {@link MemoryPurpose}. A governor resolves its {@link Row} once at creation; recording is one
 * low-contention adder increment per arena open or close, which is already a handshake with every
 * JVM thread, so the census costs nothing per row, value, or batch.
 *
 * <p>Lifetime: one instance per {@link MemoryManager}; rows live as long as the manager and their
 * number follows the distinct holder kinds, never queries or data.
 */
final class ArenaCensus {

  private static final ArenaReason[] REASONS = ArenaReason.values();
  private static final MemoryPurpose[] PURPOSES = MemoryPurpose.values();

  /** Slots per reason: one per purpose plus one for arenas of no single owner (regions). */
  private static final int SLOTS_PER_REASON = PURPOSES.length + 1;

  private final ConcurrentHashMap<String, Row> rows = new ConcurrentHashMap<>();

  /** The row of holders named like {@code holderName} in {@code pool}. */
  Row row(MemoryPool pool, String holderName) {
    String kind = holderKind(holderName);
    return rows.computeIfAbsent(pool.name() + '\u0000' + kind, key -> new Row(pool, kind));
  }

  /**
   * {@code holderName} without its per-instance identifier: trailing digits and the separators
   * before them, so {@code "query 12"} and {@code "result-7"} name the kinds {@code "query"} and
   * {@code "result"}.
   */
  static String holderKind(String holderName) {
    int end = holderName.length();
    while (end > 0 && Character.isDigit(holderName.charAt(end - 1))) {
      end--;
    }
    while (end > 0 && isSeparator(holderName.charAt(end - 1))) {
      end--;
    }
    return end == 0 ? holderName : holderName.substring(0, end);
  }

  private static boolean isSeparator(char c) {
    return c == ' ' || c == '-' || c == '_' || c == '#' || c == ':';
  }

  /** Every non-zero count, sorted by pool, kind, reason, and purpose. */
  List<MemoryStatus.ArenaCount> snapshot() {
    List<MemoryStatus.ArenaCount> counts = new ArrayList<>();
    for (Row row : rows.values()) {
      for (int slot = 0; slot < row.opened.length; slot++) {
        long opened = row.opened[slot].sum();
        long closed = row.closed[slot].sum();
        if (opened == 0 && closed == 0) {
          continue;
        }
        int purpose = slot % SLOTS_PER_REASON;
        counts.add(
            new MemoryStatus.ArenaCount(
                row.pool,
                row.kind,
                REASONS[slot / SLOTS_PER_REASON],
                purpose == PURPOSES.length ? null : PURPOSES[purpose],
                opened,
                closed));
      }
    }
    counts.sort(MemoryStatus.ArenaCount.ORDER);
    return counts;
  }

  /** The counters of one holder kind; shared by every governor of that kind. */
  static final class Row {
    private final MemoryPool pool;
    private final String kind;
    private final LongAdder[] opened = new LongAdder[REASONS.length * SLOTS_PER_REASON];
    private final LongAdder[] closed = new LongAdder[REASONS.length * SLOTS_PER_REASON];

    private Row(MemoryPool pool, String kind) {
      this.pool = pool;
      this.kind = kind;
      for (int i = 0; i < opened.length; i++) {
        opened[i] = new LongAdder();
        closed[i] = new LongAdder();
      }
    }

    /** Records one arena opened for {@code reason}; {@code purpose} is null for a region arena. */
    void opened(ArenaReason reason, MemoryPurpose purpose) {
      opened[slot(reason, purpose)].increment();
    }

    /** Records one arena closed for {@code reason}; {@code purpose} is null for a region arena. */
    void closed(ArenaReason reason, MemoryPurpose purpose) {
      closed[slot(reason, purpose)].increment();
    }

    private static int slot(ArenaReason reason, MemoryPurpose purpose) {
      return reason.ordinal() * SLOTS_PER_REASON
          + (purpose == null ? PURPOSES.length : purpose.ordinal());
    }
  }
}
