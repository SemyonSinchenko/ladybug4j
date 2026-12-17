package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The database's plan-aware memory planner. It never reserves memory: the {@link MemoryManager}
 * stays the only budget. It decides how much each live spillable consumer may hold, from measured
 * bytes only:
 *
 * <ol>
 *   <li>the room is the budget minus client-result bytes, every query's pinned and working bytes,
 *       and one batch's growth of every consumer; evictable pools count as free, because the
 *       manager evicts them on demand;
 *   <li>the room is shared max-min fairly between the queries that have consumers, each capped by
 *       its query limit minus its own pinned and working bytes and its consumers' batch growth, and
 *       a query's share evenly between its consumers: that is each consumer's entitlement and its
 *       grant;
 *   <li>a consumer at its grant may borrow room that no consumer uses now; borrowed bytes are the
 *       first that a denied reservation spills, and they are revoked at the next recomputation.
 * </ol>
 *
 * <p>Grants are recomputed on events (a query, pipeline or consumer starts or ends, state is pinned
 * or unpinned), never per batch. A planner estimate is never an input.
 *
 * <p>Lifetime: one per open database ({@code EXECUTION_GLOBAL}); thread-safe. Recomputation and
 * borrowing are serialized on the planner; spilling runs outside that lock on the denied thread.
 */
public final class MemoryPlanner {

  static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(Limits.TASK_POLL_MILLIS);

  /**
   * The planner's constants.
   *
   * @param minRunBytes the least a spillable consumer must be able to hold when its pipeline
   *     starts, so that a spill run is never tiny
   */
  public record Settings(long minRunBytes) {

    /** Two worker credit chunks (2 MiB). */
    public static Settings defaults() {
      return new Settings(2 * Limits.WORKER_CREDIT_CHUNK_BYTES);
    }

    public Settings {
      if (minRunBytes < 0) {
        throw new IllegalArgumentException("negative minimum run size: " + minRunBytes);
      }
    }
  }

  private final MemoryManager manager;
  private final SpillManager spill;
  private final Settings settings;
  private final List<QueryMemoryPlan> queries = new CopyOnWriteArrayList<>();
  private final AtomicLong recomputations = new AtomicLong();

  public MemoryPlanner(MemoryManager manager, SpillManager spill, Settings settings) {
    this.manager = manager;
    this.spill = spill;
    this.settings = settings;
  }

  /** Whether the database spills. */
  public boolean spilling() {
    return spill.enabled();
  }

  /** The planner's constants. */
  public Settings settings() {
    return settings;
  }

  SpillManager spillManager() {
    return spill;
  }

  /** Grant recomputations so far. */
  public long recomputations() {
    return recomputations.get();
  }

  /**
   * Opens the plan of one execution under {@code governor}; with spilling on it becomes the
   * governor's spill hook.
   */
  public QueryMemoryPlan openQuery(MemoryGovernor governor, long executionId) {
    QueryMemoryPlan plan = new QueryMemoryPlan(this, governor, executionId);
    queries.add(plan);
    if (spilling()) {
      governor.spillHook(plan);
    }
    return plan;
  }

  /** The open query plans; a snapshot for the memory status. */
  public List<QueryMemoryPlan> queries() {
    return List.copyOf(queries);
  }

  void remove(QueryMemoryPlan plan) {
    // With spilling off no consumer registers, so no grant changes when a query ends.
    if (queries.remove(plan) && spilling()) {
      recompute();
    }
  }

  /**
   * The bytes consumers may share: the budget minus client results, pinned and working bytes, and
   * every consumer's batch growth.
   */
  private long room() {
    long room = manager.budgetBytes() - manager.currentBytes(MemoryPool.CLIENT_RESULTS);
    for (QueryMemoryPlan plan : queries) {
      QueryMemoryPlan.Classes classes = plan.classes();
      room -= classes.pinned() + classes.working() + growth(plan);
    }
    return Math.max(0, room);
  }

  /**
   * What query {@code plan} may hold for its consumers: its limit minus pinned, working and its
   * consumers' batch growth.
   */
  private static long cap(QueryMemoryPlan plan) {
    QueryMemoryPlan.Classes classes = plan.classes();
    return Math.max(
        0, plan.governor().limitBytes() - classes.pinned() - classes.working() - growth(plan));
  }

  private static long growth(QueryMemoryPlan plan) {
    long growth = 0;
    for (SpillableConsumer consumer : plan.consumers()) {
      growth += consumer.batchGrowthBytes();
    }
    return growth;
  }

  /** Recomputes every consumer's entitlement and grant; borrowed grants are revoked. */
  synchronized void recompute() {
    recomputations.incrementAndGet();
    List<QueryMemoryPlan> active = new ArrayList<>();
    for (QueryMemoryPlan plan : queries) {
      if (!plan.consumers().isEmpty()) {
        active.add(plan);
      }
    }
    long[] caps = new long[active.size()];
    for (int q = 0; q < caps.length; q++) {
      caps[q] = cap(active.get(q));
    }
    long[] shares = waterFill(room(), caps);
    for (int q = 0; q < shares.length; q++) {
      List<SpillableConsumer> consumers = active.get(q).consumers();
      long each = consumers.isEmpty() ? 0 : shares[q] / consumers.size();
      for (SpillableConsumer consumer : consumers) {
        consumer.assign(each, each);
      }
    }
  }

  /**
   * What query {@code plan} could hold for {@code newConsumers} more consumers if they started now:
   * its max-min share of the room among the queries with consumers, counting itself.
   */
  synchronized long shareFor(QueryMemoryPlan plan, int newConsumers) {
    List<QueryMemoryPlan> active = new ArrayList<>();
    for (QueryMemoryPlan other : queries) {
      if (other == plan || !other.consumers().isEmpty()) {
        active.add(other);
      }
    }
    long[] caps = new long[active.size()];
    int self = -1;
    for (int q = 0; q < caps.length; q++) {
      caps[q] = cap(active.get(q));
      if (active.get(q) == plan) {
        self = q;
      }
    }
    if (self < 0) {
      return 0;
    }
    long share = waterFill(room(), caps)[self];
    // The query's consumers still appending keep their state; the new ones share the rest. A
    // consumer without an owner holds only sealed runs, which the new ones can spill.
    int existing = 0;
    for (SpillableConsumer consumer : plan.consumers()) {
      if (consumer.owned()) {
        existing++;
      }
    }
    return existing == 0 ? share : share * newConsumers / (existing + newConsumers);
  }

  /**
   * Max-min fair split of {@code room} between demands capped at {@code caps}: repeatedly give each
   * unsatisfied demand an even part, and hand what a capped demand does not need to the rest.
   */
  static long[] waterFill(long room, long[] caps) {
    long[] shares = new long[caps.length];
    boolean[] done = new boolean[caps.length];
    long left = room;
    int open = caps.length;
    while (open > 0 && left > 0) {
      long even = left / open;
      boolean capped = false;
      for (int i = 0; i < caps.length; i++) {
        if (!done[i] && caps[i] - shares[i] <= even) {
          left -= caps[i] - shares[i];
          shares[i] = caps[i];
          done[i] = true;
          open--;
          capped = true;
        }
      }
      if (!capped) {
        for (int i = 0; i < caps.length; i++) {
          if (!done[i]) {
            shares[i] += even;
          }
        }
        left -= even * open;
        if (even == 0) {
          break;
        }
      }
    }
    return shares;
  }

  /**
   * Raises {@code consumer}'s grant by {@code bytes} when that many bytes of the room are used by
   * no consumer now.
   */
  synchronized boolean borrow(SpillableConsumer consumer, long bytes) {
    // Another consumer counts with its grant once it borrowed, else with what it holds: room it
    // was entitled to but does not use is lent, and is spilled back when it needs it.
    long claimed = 0;
    for (QueryMemoryPlan plan : queries) {
      for (SpillableConsumer other : plan.consumers()) {
        if (other == consumer) {
          claimed += other.bytes();
        } else {
          claimed +=
              other.grant() > other.entitlement()
                  ? Math.max(other.grant(), other.bytes())
                  : other.bytes();
        }
      }
    }
    long free = room() - claimed;
    if (free < bytes) {
      return false;
    }
    long raise = Math.min(free, Math.max(bytes, settings.minRunBytes()));
    consumer.raiseGrant(consumer.grant() + raise);
    return true;
  }

  /**
   * Frees about {@code bytes} for a denied reservation of {@code requester} by spilling sealed,
   * unpinned runs on the calling thread (memory-manager "Denied reservations free spillable memory
   * themselves"): first bytes any consumer borrowed beyond its entitlement, then the requester's
   * consumers above their grants, then any of the requester's runs, largest first. Consumers whose
   * open runs hold bytes above their grants are asked to seal. Another query is never spilled below
   * its entitlement.
   *
   * @return the bytes released
   */
  long steal(QueryMemoryPlan requester, long bytes) {
    long freed = 0;
    for (QueryMemoryPlan plan : queries) {
      for (SpillableConsumer consumer : plan.consumers()) {
        if (consumer.bytes() > consumer.entitlement()) {
          consumer.assign(consumer.entitlement(), consumer.entitlement());
          freed += spillDown(consumer, consumer.entitlement(), bytes - freed, plan != requester);
          if (freed >= bytes) {
            return freed;
          }
        }
      }
    }
    List<SpillableConsumer> own = requester.consumers();
    for (SpillableConsumer consumer : own) {
      if (consumer.bytes() > consumer.grant()) {
        freed += spillDown(consumer, consumer.grant(), bytes - freed, false);
        if (freed >= bytes) {
          return freed;
        }
      }
    }
    List<Candidate> candidates = new ArrayList<>();
    for (SpillableConsumer consumer : own) {
      for (SpillableRun run : consumer.claimableLargestFirst()) {
        candidates.add(new Candidate(consumer, run, run.bytes()));
      }
    }
    candidates.sort(Comparator.comparingLong(Candidate::bytes).reversed());
    for (Candidate candidate : candidates) {
      if (freed >= bytes) {
        break;
      }
      freed += candidate.consumer().spill(candidate.run());
    }
    if (freed < bytes) {
      // What is left sits in open runs; their owners seal at their next batch boundary.
      for (SpillableConsumer consumer : own) {
        if (consumer.openBytes() > 0) {
          consumer.requestSeal();
        }
      }
    }
    return freed;
  }

  /**
   * Spills {@code consumer}'s runs, largest first, until it holds at most {@code target} or {@code
   * wanted} bytes were freed. A failure to spill another query's run, such as one whose query is
   * ending, skips that run; the requester's own spill failures propagate.
   */
  private static long spillDown(
      SpillableConsumer consumer, long target, long wanted, boolean foreign) {
    long freed = 0;
    for (SpillableRun run : consumer.claimableLargestFirst()) {
      if (freed >= wanted || consumer.bytes() <= target) {
        break;
      }
      try {
        freed += consumer.spill(run);
      } catch (RuntimeException failure) {
        if (!foreign) {
          throw failure;
        }
      }
    }
    if (consumer.bytes() > target) {
      consumer.requestSeal();
    }
    return freed;
  }

  private record Candidate(SpillableConsumer consumer, SpillableRun run, long bytes) {}

  /** Each running query's bytes by memory class, for the memory status. */
  public List<MemoryStatus.QueryMemory> queryMemory() {
    List<MemoryStatus.QueryMemory> rows = new ArrayList<>();
    for (QueryMemoryPlan plan : queries) {
      QueryMemoryPlan.Classes classes = plan.classes();
      rows.add(
          new MemoryStatus.QueryMemory(
              plan.name(),
              classes.spillable(),
              classes.pinned(),
              classes.working(),
              plan.spilledBytes()));
    }
    return rows;
  }

  /** The spill figures of the database, for the memory status. */
  public MemoryStatus.SpillStatus spillStatus() {
    if (!spilling()) {
      return MemoryStatus.SpillStatus.OFF;
    }
    return new MemoryStatus.SpillStatus(
        spill.options().directory().toAbsolutePath().normalize().toString(),
        spill.options().quotaBytes(),
        spill.usedBytes(),
        spill.highWaterBytes());
  }

  /** Each open query's entitlements, for diagnostics. */
  public synchronized long[] grants(QueryMemoryPlan plan) {
    List<SpillableConsumer> consumers = plan.consumers();
    long[] grants = new long[consumers.size()];
    for (int c = 0; c < grants.length; c++) {
      grants[c] = consumers.get(c).grant();
    }
    return Arrays.copyOf(grants, grants.length);
  }
}
