package io.github.semyonsinchenko.ladybug4j.processor;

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
 * NumOutputTuples}. Ladybug4j reports the full stage-19 metric set and exposes it as a Java API
 * value, not as a Cypher statement. A generated region keeps the per-operator scalar, selected, and
 * output rows of the operators it stands for, so profiles compare across backends, and adds its
 * vector, scalar-selected, island, and batch counters under its first operator. Every region's code
 * generation status and its statement's compile time are recorded under its first operator, so a
 * compile failure is visible in the profile as well as in the code generation report.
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
    /** Storage bytes read through page frames. */
    BYTES_READ,
    /** Storage bytes decompressed. */
    BYTES_DECOMPRESSED,
    /** Bytes copied, by any reason. */
    BYTES_COPIED,
    /**
     * Selected input rows of a row domain that a generated region evaluated on its vector path: the
     * domain has a vector block and the selection was dense; under the first operator.
     */
    VECTOR_ROWS,
    /**
     * Selected input rows a generated region evaluated on its scalar selected path, because the
     * selection was indexed or sparser than the density threshold, or because the row domain has no
     * vector block; under the first operator.
     */
    SCALAR_SELECTED_ROWS,
    /** Rows a generated region evaluated in scalar islands; under the first operator. */
    ISLAND_ROWS,
    /** Batches a generated region evaluated; zero for a region running scalar evaluators. */
    GENERATED_BATCHES,
    /**
     * Rows a generated region's string equality and containment nodes compared on the stage-08
     * vector byte path, summed over nodes; under the first operator.
     */
    STRING_VECTOR_ROWS,
    /** Rows those string nodes compared on the scalar byte path; under the first operator. */
    STRING_SCALAR_ROWS,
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
    /** Out-of-line MIN or MAX string bytes that a later value replaced. */
    AGGREGATE_STRING_GARBAGE,
    /** Entries an aggregate result source combined into their group's first entry. */
    AGGREGATE_MERGED,
    /** Groups an aggregate result source emitted. */
    AGGREGATE_GROUPS,
    /** Workers of a capped distinct sink that stopped pulling their input at the cap. */
    AGGREGATE_LIMIT_STOPS,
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
     * Checkpoint fingerprint validations of the execution: at snapshot acquisition, before each
     * published result batch, and before end-of-stream; under the root collector.
     */
    FINGERPRINT_VALIDATIONS,
    /** Validations that found the database file changed since open; under the root collector. */
    FINGERPRINT_MISMATCHES,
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
    EARLY_COMPLETION_STOPS
  }

  private static final int METRICS = Metric.values().length;

  private final int operatorCount;
  private final long[] counters;
  private final String[] indexModes;
  private final String[] joinVariants;
  private final String[] codegenStatus;
  private final long[] codegenCompileNanos;
  private final long[] pipelineWallNanos;
  private final long[] pipelineCpuNanos;
  private final int[] pipelineWorkers;
  private final long[] pipelineMemoryHighWater;

  QueryProfile(int operatorCount, int pipelineCount) {
    this.operatorCount = operatorCount;
    this.counters = new long[METRICS * operatorCount];
    this.indexModes = new String[operatorCount];
    this.joinVariants = new String[operatorCount];
    this.codegenStatus = new String[operatorCount];
    this.codegenCompileNanos = new long[operatorCount];
    this.pipelineWallNanos = new long[pipelineCount];
    this.pipelineCpuNanos = new long[pipelineCount];
    this.pipelineWorkers = new int[pipelineCount];
    this.pipelineMemoryHighWater = new long[pipelineCount];
  }

  void merge(OperatorProfile worker) {
    long[] source = worker.counters();
    for (int i = 0; i < source.length; i++) {
      counters[i] += source[i];
    }
    for (int id = 0; id < operatorCount; id++) {
      String mode = worker.indexMode(id);
      if (mode != null) {
        indexModes[id] = mode;
      }
    }
  }

  /** Adds a finalize-time value; called by the coordinating thread only. */
  void add(Metric metric, int operatorId, long value) {
    counters[metric.ordinal() * operatorCount + operatorId] += value;
  }

  /** Records the join table variant a hash-join build finalized into. */
  void recordJoinVariant(int operatorId, String variant) {
    joinVariants[operatorId] = variant;
  }

  /** Records the code generation status of the region starting at {@code firstOperatorId}. */
  void recordRegion(int firstOperatorId, String status, long compileNanos) {
    codegenStatus[firstOperatorId] = status;
    codegenCompileNanos[firstOperatorId] = compileNanos;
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

  /** A semi masker's set offsets over its mask domain, or 0 for an empty domain. */
  public double maskDensity(int operatorId) {
    long domain = get(Metric.MASK_DOMAIN, operatorId);
    return domain == 0 ? 0 : (double) get(Metric.MASK_SET_OFFSETS, operatorId) / domain;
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
          long value = get(metric, op);
          if (metric != Metric.TIME_NANOS && value != 0) {
            line.append(' ')
                .append(metric.name().toLowerCase(Locale.ROOT))
                .append('=')
                .append(value);
          }
        }
        if (indexModes[op] != null) {
          line.append(" indexMode=").append(indexModes[op]);
        }
        if (joinVariants[op] != null) {
          line.append(" joinVariant=").append(joinVariants[op]);
        }
        if (codegenStatus[op] != null) {
          line.append(" codegen=")
              .append(codegenStatus[op])
              .append(String.format(Locale.ROOT, " compile=%.3fms", codegenCompileNanos[op] / 1e6));
        }
        if (get(Metric.MASK_DOMAIN, op) != 0) {
          line.append(String.format(Locale.ROOT, " maskDensity=%.4f", maskDensity(op)));
        }
        lines.add(line.toString());
      }
    }
    return String.join("\n", lines) + "\n";
  }
}
