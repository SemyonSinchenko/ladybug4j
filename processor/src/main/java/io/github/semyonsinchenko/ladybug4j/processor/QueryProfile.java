package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.RegionFallback;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The profile of one execution: per-operator counters summed over every worker; per pipeline, the
 * same counters summed over its operators, plus wall time, CPU time summed over its workers, worker
 * count, and the governor's memory peak while it ran. CPU time and memory are per pipeline only: a
 * per-operator CPU clock read would cost more than the batch it measures, and the governor is
 * shared by every operator of the query.
 *
 * <p>Native counterpart: the {@code Profiler} summary of {@code PROFILE} ({@code
 * src/include/common/profiler.h}, {@code src/common/metric.cpp}): {@code TotalTime}, {@code
 * ExecutionTime} (self time: the operator's time minus its pipeline input's), and {@code
 * NumOutputTuples}. Ladybug4j reports the full metric set and exposes it as a Java API value, not
 * as a Cypher statement. A generated region keeps the per-operator scalar, selected, and output
 * rows of the operators it stands for, so profiles compare across backends, and adds its
 * generated-row and batch counters under its first operator. Every region's code generation status
 * and its statement's compile time are recorded under its first operator, so a compile failure is
 * visible in the profile as well as in the code generation report.
 *
 * <p>Lifetime: written by the coordinating thread only, after workers are joined; immutable once
 * the execution returns ({@code EXECUTION_GLOBAL}).
 */
public final class QueryProfile {

  /** The per-operator counters. */
  public enum Metric {
    /** Wall nanoseconds inside the operator's {@code getNextTuple}, its inputs included. */
    TIME_NANOS,
    /** Batches the operator produced. */
    BATCHES,
    /** Factorized tuples the operator produced, multiplicity included (native NumOutputTuples). */
    OUTPUT_ROWS,
    /** Selected positions of the operator's own output chunk. */
    SELECTED_ROWS,
    /** Morsels a source handed to its worker. */
    MORSELS,
    /** Neighbors a CSR extend emitted. */
    EXPANSIONS,
    /** Rows a flatten exposed one at a time, or a sink materialized from factorized tuples. */
    FLATTENED_ROWS,
    /**
     * Runs of bound nodes a flat-bound extend captured at once from the parents its upstream extend
     * of the same bound vector serves, instead of one capture per bound node.
     */
    BOUND_RUNS,
    /** Storage bytes read through page frames. */
    BYTES_READ,
    /** Storage bytes decompressed. */
    BYTES_DECOMPRESSED,
    /** Bytes copied, by any reason. */
    BYTES_COPIED,
    /**
     * Selected input rows a region's generated loops evaluated, summed over its row domains; under
     * the first operator. A region that runs the scalar evaluators reports none.
     */
    GENERATED_ROWS,
    /** Batches a generated region evaluated; zero for a region running scalar evaluators. */
    GENERATED_BATCHES,
    /**
     * Batches an adaptive region evaluated on the build-time kernels; zero outside adaptive mode.
     * With {@link #GENERATED_BATCHES} it adds up to the batches the region's input produced.
     */
    INTERPRETED_BATCHES,
    /**
     * Nanoseconds an adaptive region's own scalar operators spent on its interpreted batches,
     * without the input they pulled; the adaptive trigger's measured time.
     */
    /**
     * Rows a compiled stage evaluated with its Vector API compare-to-bitmask flavor; the other
     * generated rows ran the stage's scalar loops.
     */
    VECTOR_FLAVOR_ROWS,
    INTERPRETED_REGION_NANOS,
    /** Workers of an adaptive region that switched from the build-time kernels to a stage. */
    SWITCHED_WORKERS,
    /**
     * Changes of an adaptive region's or operator stage's preferred path from its stage back to the
     * build-time kernels.
     */
    SWITCHED_BACK,
    /** Morsels of an adaptive region or operator stage run on the path it does not prefer. */
    EXPLORED_MORSELS,
    /** Batches an operator stage ran while its class was cold, to warm it. */
    COLD_BATCHES,
    /**
     * Nanoseconds an operator stage's cold batches took beyond the interpreted path's average for
     * as many batches.
     */
    COLD_EXTRA_NANOS,
    /**
     * Nanoseconds an adaptive region's own generated stage spent on the batches it ran, without the
     * input it pulled; compared with {@link #INTERPRETED_REGION_NANOS} per input row.
     */
    GENERATED_REGION_NANOS,
    /**
     * Nanoseconds an adaptive region's workers spent warming its new stage on copies of their
     * batches' evaluation, whose results are discarded.
     */
    WARMUP_NANOS,
    /** Evaluations an adaptive region's workers ran to warm its new stage. */
    WARMUP_RUNS,
    /** Rows entering an operator's scalar evaluators, or the generated stage standing for it. */
    SCALAR_ROWS,
    /** Cancellation checks the operator performed. */
    CANCELLATION_CHECKS,
    /** Storage pages read. */
    PAGES_READ,
    /** Tuples a hash-join build stored; null keys are not stored. */
    BUILD_ROWS,
    /** Native bytes of a finalized join table: row chunks, list stores, and directory. */
    JOIN_TABLE_BYTES,
    /** Non-null probe keys a hash-join probe looked up. */
    PROBE_ROWS,
    /** Matched probe and build tuple pairs a hash-join probe emitted. */
    MATCHES,
    /**
     * Flat outer rows a primary-key lookup join resolved, one per row whatever its key: null,
     * another table's, out of range, deleted, or matched.
     */
    LOOKUPS,
    /** Offsets set in a semi masker's merged masks. */
    MASK_SET_OFFSETS,
    /** Offsets a semi masker's masks cover: the summed cardinality of its node tables. */
    MASK_DOMAIN,
    /** Node-scan morsels a semi mask skipped before their storage range was opened. */
    MASK_GROUPS_SKIPPED,
    /** Pages a node scan skipped because a semi mask left a range empty. */
    MASK_PAGES_SKIPPED,
    /** Node rows a semi mask removed inside scanned ranges. */
    MASK_ROWS_FILTERED,
    /** Neighbors a semi mask removed from an extension. */
    MASK_EDGES_FILTERED,
    /**
     * Rows a scan's pushed predicates removed: zone-map segment drops and scan predicates (change
     * 126).
     */
    PREDICATE_ROWS_DROPPED,
    /**
     * Dictionary entries a node scan evaluated a string predicate on in place of its rows, each
     * once per segment.
     */
    PREDICATE_DICTIONARY_VALUES,
    /**
     * Rows a node scan evaluated a string predicate on at their stored bytes, without copying the
     * values into its vector.
     */
    PREDICATE_IN_PLACE_VALUES,
    /**
     * Batches a scan started in another order of its predicates than its previous batch: changes of
     * the statement's measured order a worker followed.
     */
    PREDICATE_ORDER_CHANGES,
    /**
     * Committed edges of served bound nodes an extend never read because a temporal adjacency
     * proved them outside its owned window.
     */
    ADJACENCY_EDGES_SKIPPED,
    /** Nanoseconds an extend spent building a temporal adjacency on first use. */
    ADJACENCY_BUILD_NANOS,
    /** Factorized tuples an aggregate sink consumed, multiplicity included. */
    AGGREGATE_INPUT_ROWS,
    /** Entries an aggregate sink stored: one per group, worker, and directory run. */
    AGGREGATE_ENTRIES,
    /** Worker directory resets of an aggregate sink; each closed a run in every partition. */
    AGGREGATE_RESETS,
    /** Entries in an aggregate sink's DISTINCT tables. */
    AGGREGATE_DISTINCT_ENTRIES,
    /** Native bytes of an aggregate sink's finalized tables, string stores included. */
    AGGREGATE_STATE_BYTES,
    /**
     * Entries of an aggregate sink's distinct state ({@link DistinctState}) whose keys equal an
     * earlier entry of another worker or directory run: found by the result source's merge.
     */
    AGGREGATE_DISTINCT_DUPLICATES,
    /** Out-of-line MIN or MAX string bytes that a later value replaced. */
    AGGREGATE_STRING_GARBAGE,
    /** Entries an aggregate result source combined into their group's first entry. */
    AGGREGATE_MERGED,
    /** Groups an aggregate result source emitted. */
    AGGREGATE_GROUPS,
    /** Workers of a capped distinct sink that stopped pulling their input at the cap. */
    AGGREGATE_LIMIT_STOPS,
    /**
     * Batches of an aggregate sink whose group handles came from its small key domain ({@link
     * KeyDomainHandles}) without hashing or probing the directory.
     */
    AGGREGATE_KEY_DOMAIN_BATCHES,
    /** Memory bytes of an operator's runs written to spill files. */
    SPILLED_BYTES,
    /** Runs of an operator written to spill files. */
    SPILLED_RUNS,
    /** Runs of an operator that a thread other than their owner spilled at a denied reservation. */
    STOLEN_RUNS,
    /** Memory bytes of an operator's spilled runs that its reader restored. */
    SPILL_READ_BACK_BYTES,
    /** Merge passes over sub-partitions of partitions larger than the reader's room. */
    SPILL_MERGE_PASSES,
    /**
     * Probe passes of a spilled hash join's table, on its build: one when the table was loaded
     * whole.
     */
    SPILL_PROBE_PASSES,
    /** Result rows an order-by sink was offered, factorization and multiplicity expanded. */
    ORDER_BY_INPUT_ROWS,
    /** Sort rows an order-by sink stored, including rows a later top-k reduction dropped. */
    ORDER_BY_ROWS_STORED,
    /** Sorted runs an order-by sink published. */
    ORDER_BY_RUNS,
    /** Peak native bytes of an order-by sink's runs, summed over workers. */
    ORDER_BY_STATE_BYTES,
    /** Reductions a top-k sink ran: sorts that kept the first skip + limit rows. */
    TOP_K_REDUCTIONS,
    /** Sort rows a top-k sink's boundary filter rejected before storing them. */
    TOP_K_BOUNDARY_REJECTED,
    /**
     * Checkpoint fingerprint validations of the execution: one, at snapshot acquisition, under the
     * root collector. No validation runs while the execution reads.
     */
    FINGERPRINT_VALIDATIONS,
    /**
     * Early completions of the operator's pipeline: a limit that passed its last row, or a capped
     * distinct sink that reached its cap. At most one per operator and execution, under the
     * completing operator; separate from cancellation.
     */
    EARLY_COMPLETIONS,
    /**
     * Worker stops caused by observing an early completion of the pipeline, under the operator that
     * observed it before pulling its input or claiming a morsel; at most one per worker.
     */
    EARLY_COMPLETION_STOPS,
    /** Source searches started by a recursive operator. */
    RECURSIVE_SOURCE_RUNS,
    /**
     * Walks a recursive operator ran from its output end over the reversed graph, because that
     * end's mask held fewer nodes: one per execution.
     */
    REVERSED_WALKS,
    /**
     * Walks a recursive operator ran with its sources partitioned over the workers, each worker
     * running its own sources: one per execution.
     */
    PARALLEL_SOURCE_WALKS,
    /** Complete reported frontiers, including each source's level zero. */
    RECURSIVE_LEVELS,
    /** Entries summed over complete reported frontiers. */
    FRONTIER_ENTRIES,
    /** Visible neighbour rows read by recursive scans. */
    RECURSIVE_EDGES_SCANNED,
    /** Neighbour rows before edge-step selection. */
    EDGE_STEP_ROWS_IN,
    /** Neighbour rows after edge-step selection. */
    EDGE_STEP_ROWS_OUT,
    /** Neighbour batches passed to an edge step. */
    EDGE_STEP_CALLS,
    /** One-way transitions from sparse to dense frontiers. */
    FRONTIER_DENSE_SWITCHES,
    /** Expansion rounds executed on the coordinator. */
    LEVELS_INLINE,
    /** Expansion rounds dispatched to scheduler jobs. */
    LEVELS_DISPATCHED,
    /** Parent records a recursive extend's recording runs appended. */
    RECURSIVE_PARENT_RECORDS,
    /** Paths a recursive extend's enumerator considered, including those its semantic rejected. */
    RECURSIVE_PATHS_ENUMERATED,
    /** Paths a recursive extend wrote as result rows. */
    RECURSIVE_PATHS_EMITTED,
    /**
     * Frontier entries a time-respecting search folded into an entry of equal node and state by
     * adding multiplicities.
     */
    TIME_RESPECTING_MERGED_ENTRIES,
    /**
     * Entry-edge steps a time-respecting search rejected by its condition: walks that were never
     * extended.
     */
    TIME_RESPECTING_REJECTED_STEPS,
    /** Source batches a time-respecting search ran. */
    TIME_RESPECTING_SOURCE_BATCHES,
    /** Batches after which a time-respecting search halved its batch size by the entry cap. */
    TIME_RESPECTING_BATCH_SPLITS,
    /** Sources of a distinct-sources extend whose search stopped at their first emission. */
    TIME_RESPECTING_SOURCES_COMPLETED_EARLY,
    /** Entries a time-respecting search dropped because an entry of equal node dominated them. */
    TIME_RESPECTING_DOMINATED_ENTRIES,
    /**
     * Index rebuilds that an index lookup operator's first use asked for and the memory budget or
     * an entry limit denied; the operator then reports index mode {@code SCAN}.
     */
    INDEX_REBUILD_DENIALS,
    /**
     * Lookups an index lookup operator answered by scanning the key column because the index's
     * rebuild was denied.
     */
    INDEX_SCAN_LOOKUPS
  }

  private static final int METRICS = Metric.values().length;

  /**
   * The distinct state of an aggregate sink when it finalized: its {@code DISTINCT} tables, or its
   * main table when it has no aggregates. Used bytes count stored entries only: {@code keyBytes}
   * and {@code payloadBytes} the column buffers at each chunk's row count plus their out-of-line
   * bytes (a {@code DISTINCT} table's payload is its group hash), {@code hashBytes} and {@code
   * linkBytes} 8 bytes per entry each, and {@code valueBytes} the list references, aggregate state,
   * list stores, and string store. {@code slackBytes} is the unused chunk capacity, and {@code
   * roundingBytes} what the allocator's rounding policy added to each chunk's requested bytes.
   * {@code directoryBytes} is the summed peak of the workers' insert-or-find directories, released
   * at combine, so not part of {@link #residentBytes}. {@code entries} counts one entry per key,
   * worker, and directory run.
   */
  public record DistinctState(
      long entries,
      long keyBytes,
      long payloadBytes,
      long hashBytes,
      long linkBytes,
      long valueBytes,
      long slackBytes,
      long roundingBytes,
      long directoryBytes) {

    public static final DistinctState EMPTY = new DistinctState(0, 0, 0, 0, 0, 0, 0, 0, 0);

    /** The bytes the state holds after its sink finalized: every component but the directories. */
    public long residentBytes() {
      return keyBytes
          + payloadBytes
          + hashBytes
          + linkBytes
          + valueBytes
          + slackBytes
          + roundingBytes;
    }

    public DistinctState plus(DistinctState other) {
      return new DistinctState(
          entries + other.entries,
          keyBytes + other.keyBytes,
          payloadBytes + other.payloadBytes,
          hashBytes + other.hashBytes,
          linkBytes + other.linkBytes,
          valueBytes + other.valueBytes,
          slackBytes + other.slackBytes,
          roundingBytes + other.roundingBytes,
          directoryBytes + other.directoryBytes);
    }
  }

  /**
   * The execution governor's owner allocations, arena creations and closes, and its
   * execution-region counters ({@code null} unless the governor ran in the {@code EXECUTION_REGION}
   * segment lifetime mode), recorded once after the governor closed.
   */
  public record ExecutionMemory(
      long ownersAllocated,
      long arenasCreated,
      long arenasClosed,
      MemoryMetrics.RegionSnapshot region) {}

  private final int operatorCount;
  private final long[] counters;
  private final String[] indexModes;
  private final String[] adjacencyModes;
  private final String[] joinVariants;
  private final String[] codegenStatus;
  private final long[] codegenCompileNanos;
  private final long[] codegenQueueWaitNanos;
  private final boolean[] adaptiveRegion;
  private final String[] codegenSwitchFailure;
  private final long[] pipelineWallNanos;
  private final long[] pipelineCpuNanos;
  private final int[] pipelineWorkers;
  private final long[] pipelineMemoryHighWater;
  // Per operator, allocated at the first aggregate sink that records one.
  private DistinctState[] distinctStates;
  // Recorded when production ends, after the execution governor closed.
  private volatile ExecutionMemory executionMemory;

  QueryProfile(int operatorCount, int pipelineCount) {
    this.operatorCount = operatorCount;
    this.counters = new long[METRICS * operatorCount];
    this.indexModes = new String[operatorCount];
    this.adjacencyModes = new String[operatorCount];
    this.joinVariants = new String[operatorCount];
    this.codegenStatus = new String[operatorCount];
    this.codegenCompileNanos = new long[operatorCount];
    this.codegenQueueWaitNanos = new long[operatorCount];
    this.adaptiveRegion = new boolean[operatorCount];
    this.codegenSwitchFailure = new String[operatorCount];
    this.pipelineWallNanos = new long[pipelineCount];
    this.pipelineCpuNanos = new long[pipelineCount];
    this.pipelineWorkers = new int[pipelineCount];
    this.pipelineMemoryHighWater = new long[pipelineCount];
  }

  public void merge(OperatorProfile worker) {
    long[] source = worker.counters();
    for (int i = 0; i < source.length; i++) {
      counters[i] += source[i];
    }
    for (int id = 0; id < operatorCount; id++) {
      String mode = worker.indexMode(id);
      if (mode != null) {
        indexModes[id] = mode;
      }
      adjacencyModes[id] =
          OperatorProfile.combineAdjacencyModes(adjacencyModes[id], worker.adjacencyMode(id));
      String switchFailure = worker.switchFailure(id);
      if (switchFailure != null && codegenSwitchFailure[id] == null) {
        codegenSwitchFailure[id] = switchFailure;
      }
    }
  }

  /** Adds a finalize-time value; called by the coordinating thread only. */
  public void add(Metric metric, int operatorId, long value) {
    counters[metric.ordinal() * operatorCount + operatorId] += value;
  }

  /** Records the join table variant a hash-join build finalized into. */
  public void recordJoinVariant(int operatorId, String variant) {
    joinVariants[operatorId] = variant;
  }

  /** Records the code generation status of the region starting at {@code firstOperatorId}. */
  void recordRegion(int firstOperatorId, String status, long compileNanos) {
    recordRegion(firstOperatorId, status, compileNanos, 0, false);
  }

  /**
   * Records the code generation status, compile time, queue wait, and whether the region is
   * adaptive, so the rendering can report the adaptive-only fields.
   */
  void recordRegion(
      int firstOperatorId,
      String status,
      long compileNanos,
      long queueWaitNanos,
      boolean adaptive) {
    codegenStatus[firstOperatorId] = status;
    codegenCompileNanos[firstOperatorId] = compileNanos;
    codegenQueueWaitNanos[firstOperatorId] = queueWaitNanos;
    adaptiveRegion[firstOperatorId] = adaptive;
  }

  void recordPipeline(int pipelineId, long wallNanos, long cpuNanos, int workers, long highWater) {
    pipelineWallNanos[pipelineId] += wallNanos;
    pipelineCpuNanos[pipelineId] += cpuNanos;
    pipelineWorkers[pipelineId] = workers;
    pipelineMemoryHighWater[pipelineId] = Math.max(pipelineMemoryHighWater[pipelineId], highWater);
  }

  /** The summed counter of {@code metric} for operator {@code operatorId}. */
  public long get(Metric metric, int operatorId) {
    return counters[metric.ordinal() * operatorCount + operatorId];
  }

  /** The total of {@code metric} over every operator. */
  public long total(Metric metric) {
    long total = 0;
    for (int id = 0; id < operatorCount; id++) {
      total += get(metric, id);
    }
    return total;
  }

  /** Native {@code ExecutionTime}: the operator's time minus its pipeline input's time. */
  public long selfNanos(PhysicalPlan plan, int operatorId) {
    PhysicalOperator operator = plan.operator(operatorId);
    long time = get(Metric.TIME_NANOS, operatorId);
    if (!operator.isSource() && !operator.children().isEmpty()) {
      time -= get(Metric.TIME_NANOS, operator.children().getFirst().id());
    }
    return Math.max(0, time);
  }

  /** The index access mode an operator used ({@code NATIVE} or {@code REBUILT}), or null. */
  public String indexMode(int operatorId) {
    return indexModes[operatorId];
  }

  /**
   * The adjacency access paths an extend's workers used: {@code REBUILT} when it read through a
   * temporal adjacency, {@code SCAN(<reason>)} when it read every edge, several of them separated
   * by {@code |} when its morsels differed; null for an extend without a planned temporal adjacency
   * and for every other operator. Never {@code NATIVE}.
   */
  public String adjacencyMode(int operatorId) {
    return adjacencyModes[operatorId];
  }

  /** The join table variant ({@code DIRECT}, {@code CHAINED}, or {@code EMPTY}), or null. */
  public String joinVariant(int operatorId) {
    return joinVariants[operatorId];
  }

  /**
   * The code generation status of the region starting at {@code operatorId}: {@code GENERATED},
   * {@code NOT_COMPILED}, or its fallback reason; null when no region starts there or the execution
   * had no code generation backend.
   */
  public String codegenStatus(int operatorId) {
    return codegenStatus[operatorId];
  }

  /**
   * The nanoseconds the statement spent compiling the region starting at {@code operatorId}, failed
   * compilations included; zero on a cache hit or when nothing was compiled.
   */
  public long codegenCompileNanos(int operatorId) {
    return codegenCompileNanos[operatorId];
  }

  /**
   * The nanoseconds the region starting at {@code operatorId} spent queued for a background
   * compilation; zero when it was not compiled in the background.
   */
  public long codegenQueueWaitNanos(int operatorId) {
    return codegenQueueWaitNanos[operatorId];
  }

  /** Whether the region starting at {@code operatorId} runs in adaptive mode. */
  public boolean adaptiveRegion(int operatorId) {
    return adaptiveRegion[operatorId];
  }

  /**
   * Records why a worker could not adopt the published generated stage and stayed on the build-time
   * kernels; only the first reason of a region is kept.
   */
  void recordSwitchFailure(int firstOperatorId, String reason) {
    if (codegenSwitchFailure[firstOperatorId] == null) {
      codegenSwitchFailure[firstOperatorId] = reason;
    }
  }

  /** The reason an adaptive region stayed interpreted after a switch attempt, or {@code null}. */
  public String codegenSwitchFailure(int operatorId) {
    return codegenSwitchFailure[operatorId];
  }

  /** A semi masker's set offsets over its mask domain, or 0 for an empty domain. */
  public double maskDensity(int operatorId) {
    long domain = get(Metric.MASK_DOMAIN, operatorId);
    return domain == 0 ? 0 : (double) get(Metric.MASK_SET_OFFSETS, operatorId) / domain;
  }

  /** Records an aggregate sink's distinct state when it finalizes; on the coordinating thread. */
  public void recordDistinctState(int operatorId, DistinctState state) {
    if (distinctStates == null) {
      distinctStates = new DistinctState[operatorCount];
    }
    distinctStates[operatorId] = state;
  }

  /** An aggregate sink's distinct state when it finalized, or {@code null} for other operators. */
  public DistinctState distinctState(int operatorId) {
    return distinctStates == null ? null : distinctStates[operatorId];
  }

  /**
   * An aggregate sink's distinct-state bytes per distinct entry: its resident bytes over its stored
   * entries minus the duplicates its result source merged, or 0 without distinct entries. Exact
   * once the result source has read every partition.
   */
  public double distinctStateBytesPerEntry(int operatorId) {
    DistinctState state = distinctState(operatorId);
    if (state == null) {
      return 0;
    }
    long distinct = state.entries() - get(Metric.AGGREGATE_DISTINCT_DUPLICATES, operatorId);
    return distinct <= 0 ? 0 : (double) state.residentBytes() / distinct;
  }

  /** The coordinator-measured wall time of one pipeline. */
  public long pipelineWallNanos(int pipelineId) {
    return pipelineWallNanos[pipelineId];
  }

  /** The CPU time of one pipeline, summed over its workers. */
  public long pipelineCpuNanos(int pipelineId) {
    return pipelineCpuNanos[pipelineId];
  }

  /** The number of workers that ran one pipeline. */
  public int pipelineWorkers(int pipelineId) {
    return pipelineWorkers[pipelineId];
  }

  /** The total of {@code metric} over the operators of pipeline {@code pipelineId}. */
  public long pipelineTotal(PhysicalPlan plan, int pipelineId, Metric metric) {
    long total = 0;
    for (Pipeline pipeline : plan.pipelines()) {
      if (pipeline.id() == pipelineId) {
        for (PhysicalOperator operator : pipeline.operators()) {
          total += get(metric, operator.id());
        }
      }
    }
    return total;
  }

  /** The governor's live-plus-reserved memory peak while one pipeline ran. */
  public long pipelineMemoryHighWater(int pipelineId) {
    return pipelineMemoryHighWater[pipelineId];
  }

  /**
   * Records the execution governor's memory facts; called once when production ends, after the
   * governor closed and before the profile is published.
   */
  public void recordExecutionMemory(ExecutionMemory memory) {
    executionMemory = memory;
  }

  /** The execution governor's memory facts, or {@code null} before production ended. */
  public ExecutionMemory executionMemory() {
    return executionMemory;
  }

  /** The profile printed next to the explain tree of {@code plan}, one line per operator. */
  public String render(PhysicalPlan plan) {
    List<String> lines = new ArrayList<>();
    for (Pipeline pipeline : plan.pipelines()) {
      int id = pipeline.id();
      lines.add(
          String.format(
              Locale.ROOT,
              "pipeline %d: workers=%d wall=%.3fms cpu=%.3fms memoryHighWater=%d morsels=%d"
                  + " batches=%d cancellationChecks=%d",
              id,
              pipelineWorkers[id],
              pipelineWallNanos[id] / 1e6,
              pipelineCpuNanos[id] / 1e6,
              pipelineMemoryHighWater[id],
              pipelineTotal(plan, id, Metric.MORSELS),
              pipelineTotal(plan, id, Metric.BATCHES),
              pipelineTotal(plan, id, Metric.CANCELLATION_CHECKS)));
      List<PhysicalOperator> operators = pipeline.operators();
      for (int i = operators.size() - 1; i >= 0; i--) {
        PhysicalOperator operator = operators.get(i);
        int op = operator.id();
        StringBuilder line =
            new StringBuilder("  #")
                .append(op)
                .append(' ')
                .append(operator.type().name())
                .append(String.format(Locale.ROOT, " self=%.3fms", selfNanos(plan, op) / 1e6));
        for (Metric metric : Metric.values()) {
          if (metric == Metric.INTERPRETED_BATCHES
              || metric == Metric.INTERPRETED_REGION_NANOS
              || metric == Metric.SWITCHED_WORKERS
              || metric == Metric.SWITCHED_BACK
              || metric == Metric.EXPLORED_MORSELS
              || metric == Metric.GENERATED_REGION_NANOS
              || metric == Metric.WARMUP_NANOS
              || metric == Metric.WARMUP_RUNS) {
            // Adaptive-only fields, printed with the code generation status below.
            continue;
          }
          long value = get(metric, op);
          if (metric != Metric.TIME_NANOS && value != 0) {
            line.append(' ')
                .append(metric.name().toLowerCase(Locale.ROOT))
                .append('=')
                .append(value);
          }
        }
        DistinctState distinct = distinctState(op);
        if (distinct != null) {
          line.append(
              String.format(
                  Locale.ROOT,
                  " distinct_state=[entries=%d keys=%d payloads=%d hashes=%d links=%d values=%d"
                      + " slack=%d rounding=%d directories=%d bytes_per_entry=%.1f]",
                  distinct.entries(),
                  distinct.keyBytes(),
                  distinct.payloadBytes(),
                  distinct.hashBytes(),
                  distinct.linkBytes(),
                  distinct.valueBytes(),
                  distinct.slackBytes(),
                  distinct.roundingBytes(),
                  distinct.directoryBytes(),
                  distinctStateBytesPerEntry(op)));
        }
        if (indexModes[op] != null) {
          line.append(" indexMode=").append(indexModes[op]);
        }
        if (adjacencyModes[op] != null) {
          line.append(" adjacency=").append(adjacencyModes[op]);
        }
        if (joinVariants[op] != null) {
          line.append(" joinVariant=").append(joinVariants[op]);
        }
        if (codegenStatus[op] != null) {
          line.append(" codegen=")
              .append(codegenStatus[op])
              .append(String.format(Locale.ROOT, " compile=%.3fms", codegenCompileNanos[op] / 1e6));
          if (adaptiveRegion[op]) {
            line.append(
                String.format(
                    Locale.ROOT,
                    " queue=%.3fms switched=%d interpreted=%d interpretedTime=%.3fms"
                        + " switchedBack=%d explored=%d generatedTime=%.3fms warmup=%d"
                        + " warmupTime=%.3fms",
                    codegenQueueWaitNanos[op] / 1e6,
                    get(Metric.SWITCHED_WORKERS, op),
                    get(Metric.INTERPRETED_BATCHES, op),
                    get(Metric.INTERPRETED_REGION_NANOS, op) / 1e6,
                    get(Metric.SWITCHED_BACK, op),
                    get(Metric.EXPLORED_MORSELS, op),
                    get(Metric.GENERATED_REGION_NANOS, op) / 1e6,
                    get(Metric.WARMUP_RUNS, op),
                    get(Metric.WARMUP_NANOS, op) / 1e6));
            if (codegenSwitchFailure[op] != null) {
              line.append(" switchFailed=").append(codegenSwitchFailure[op]);
            }
          }
        }
        if (get(Metric.MASK_DOMAIN, op) != 0) {
          line.append(String.format(Locale.ROOT, " maskDensity=%.4f", maskDensity(op)));
        }
        lines.add(line.toString());
      }
    }
    ExecutionMemory memory = executionMemory;
    if (memory != null) {
      StringBuilder line =
          new StringBuilder("memory: owners=")
              .append(memory.ownersAllocated())
              .append(" arenasCreated=")
              .append(memory.arenasCreated())
              .append(" arenasClosed=")
              .append(memory.arenasClosed());
      MemoryMetrics.RegionSnapshot region = memory.region();
      if (region != null) {
        line.append(" regionChunks=")
            .append(region.chunks())
            .append(" regionBytes=")
            .append(region.bytes())
            .append(" closedUnreleasedHighWater=")
            .append(region.closedUnreleasedHighWaterBytes());
        for (RegionFallback reason : RegionFallback.values()) {
          line.append(" fallback")
              .append(reason.name().charAt(0))
              .append(reason.name().substring(1).toLowerCase(Locale.ROOT))
              .append('=')
              .append(region.fallbacks(reason));
        }
      }
      lines.add(line.toString());
    }
    return String.join("\n", lines) + "\n";
  }
}
