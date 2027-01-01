package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code processor} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class ProcessorContracts {

  /** Groups chunks, multiplicities, and factorization domains for one operator pipeline. */
  public static final SupportEntry RESULT_SET =
      implemented(
          "processor",
          "ResultSet",
          "LBJ-processor-result-set",
          Set.of(StateOwnership.WORKER_LOCAL, StateOwnership.BATCH_LOCAL),
          "closeable grouping of ordered DataChunks with positive checked multiplicity");

  /** Bounded per-worker/per-pipeline pool of reusable result-set slots. */
  public static final SupportEntry RESULT_SET_POOL =
      implemented(
          "processor",
          "ResultSetPool",
          "LBJ-processor-result-set-pool",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "bounded result-slot reuse on the common chunk-pool slot protocol: shell-paired "
              + "generations, alternating result-state shapes, published-slot discard, and leak "
              + "diagnostics at close");

  /** A prepared statement's worker data chunks kept between its executions. */
  public static final SupportEntry RETAINED_CHUNKS =
      implemented(
          "processor",
          "RetainedChunks",
          "LBJ-processor-retained-chunks",
          Set.of(
              StateOwnership.STATEMENT_RETAINED,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "per-statement cache of worker result-set and operator chunks in the DERIVED pool: taken"
              + " exclusively and reset per execution, given back only after a normal end with"
              + " every buffer still statement-owned, evictable while idle");

  /** Worker- and batch-local borrow handle of one pooled result generation. */
  public static final SupportEntry POOLED_RESULT =
      implemented(
          "processor",
          "PooledResult",
          "LBJ-processor-pooled-result",
          Set.of(StateOwnership.WORKER_LOCAL, StateOwnership.BATCH_LOCAL),
          "generation-guarded borrow handle over one pooled result slot; markPublished discards "
              + "both slots at close and a double return is rejected");

  /** StageBackend. */
  public static final SupportEntry STAGE_BACKEND =
      implemented(
          "processor",
          "StageBackend",
          "LBJ-processor-stage-backend",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the one boundary from execution to code generation: per-statement stage preparation,"
              + " execution bindings, region status and explain text; the interpreter backend"
              + " prepares no stage, and the optional codegen module implements it");

  /** PhysicalOperator. */
  public static final SupportEntry PHYSICAL_OPERATOR =
      implemented(
          "processor",
          "PhysicalOperator",
          "LBJ-processor-physical-operator",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "sealed immutable prototypes creating per-execution shared state and per-worker local"
              + " instances; children[0] is the pipeline input");

  /** PhysicalOperatorType. */
  public static final SupportEntry PHYSICAL_OPERATOR_TYPE =
      implemented(
          "processor",
          "PhysicalOperatorType",
          "LBJ-processor-physical-operator-type",
          Set.of(),
          "native PhysicalOperatorType names of the mapped operators, implemented and deferred,"
              + " with explicit stable codes");

  /** PhysicalPlan. */
  public static final SupportEntry PHYSICAL_PLAN =
      implemented(
          "processor",
          "PhysicalPlan",
          "LBJ-processor-physical-plan",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "immutable operator tree rooted at a result collector, pipelines in dependency order,"
              + " deterministic explain output");

  /** PhysicalMapper. */
  public static final SupportEntry PHYSICAL_MAPPER =
      implemented(
          "processor",
          "PhysicalMapper",
          "LBJ-processor-physical-mapper",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "root-first mapping of optimized read-only plans with deterministic post-order IDs, root"
              + " result collector, pipeline data positions, and stable diagnostics for deferred"
              + " operators and unavailable planned index modes before any side effect");

  /** Maps bound expressions to binder-free evaluator descriptions. */
  public static final SupportEntry EXPRESSION_MAPPER =
      implemented(
          "processor",
          "ExpressionMapper",
          "LBJ-processor-expression-mapper",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "input-first resolution by unique name, literals, scalar functions with a kernel"
              + " descriptor, and CASE with a typed ELSE; stable diagnostics for unresolvable"
              + " expressions, aggregates, and overloads without a scalar kernel");

  /** The binder's list-constant evaluator over the production expression evaluators. */
  public static final SupportEntry CONSTANT_EXPRESSION_EVALUATOR =
      implemented(
          "processor",
          "ConstantExpressionEvaluator",
          "LBJ-processor-constant-expression-evaluator",
          Set.of(),
          "one-shot evaluation of a mapped constant through the generated kernels under a lazily"
              + " opened child governor; BOOL, integer, DATE and STRING results become bound"
              + " values");

  /** ResultSetDescriptor. */
  public static final SupportEntry RESULT_SET_DESCRIPTOR =
      implemented(
          "processor",
          "ResultSetDescriptor",
          "LBJ-processor-result-set-descriptor",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one chunk descriptor per factorization group of the sink's input schema plus"
              + " operator-owned single-value chunks");

  /** StorageView. */
  public static final SupportEntry STORAGE_VIEW =
      implemented(
          "processor",
          "StorageView",
          "LBJ-processor-storage-view",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "borrowed catalog, node-table sources, and per-group relationship-table sources a plan "
              + "reads");

  /** Pipeline. */
  public static final SupportEntry PIPELINE =
      implemented(
          "processor",
          "Pipeline",
          "LBJ-processor-pipeline",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.EXECUTION_GLOBAL),
          "source, streaming operators, and sink cut exactly at sinks, with explicit dependencies,"
              + " a descriptor, and generated-block regions");

  /** ExpressionStageRegion. */
  public static final SupportEntry EXPRESSION_STAGE_REGION =
      implemented(
          "processor",
          "ExpressionStageRegion",
          "LBJ-processor-expression-stage-region",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "maximal runs of adjacent filters and projections with their input and output data"
              + " positions, ordered filter and projection steps, row domains, and flat chunks");

  /** RegionStage. */
  public static final SupportEntry REGION_STAGE =
      implemented(
          "processor",
          "RegionStage",
          "LBJ-processor-region-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.WORKER_LOCAL),
          "replaces the operator instances of one expression-stage region with one worker-local"
              + " state that reproduces their batches, selections, and row counts");

  /** ScanPredicateStage. */
  public static final SupportEntry SCAN_PREDICATE_KERNEL =
      implemented(
          "processor",
          "ScanPredicateStage",
          "LBJ-processor-scan-predicate-kernel",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.WORKER_LOCAL),
          "evaluates one predicate stage of a node or relationship scan through a generated stage"
              + " over the scan's chunk, agreeing with the interpreted evaluator on rows and"
              + " errors");

  /** PredicateScan. */
  public static final SupportEntry PREDICATE_SCAN =
      implemented(
          "processor",
          "PredicateScan",
          "LBJ-processor-predicate-scan",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "node and relationship scans list one single-filter region per scan predicate stage for"
              + " code generation, and evaluate a stage through its bound kernel when one is"
              + " bound");

  /** OperatorStage. */
  public static final SupportEntry OPERATOR_STAGE =
      implemented(
          "processor",
          "OperatorStage",
          "LBJ-processor-operator-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.WORKER_LOCAL),
          "runs the per-type row work of a hash, aggregate or top-k operator as a generated stage"
              + " over the operator's own worker state, which the operator keeps owning");

  /** KeyHashStage. */
  public static final SupportEntry KEY_HASH_STAGE =
      implemented(
          "processor",
          "KeyHashStage",
          "LBJ-processor-key-hash-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.WORKER_LOCAL),
          "hashes one key schema through a generated stage, equal to the interpreted hash paths of"
              + " the hash aggregate, the distinct sink and the hash-join build and probe");

  /** AggregateStep. */
  public static final SupportEntry AGGREGATE_STEP =
      implemented(
          "processor",
          "AggregateStep",
          "LBJ-processor-aggregate-step",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "describes one aggregate of a sink - kind, value type, state offsets, DISTINCT - for a"
              + " generated update stage");

  /** AggregateStage. */
  public static final SupportEntry AGGREGATE_STAGE =
      implemented(
          "processor",
          "AggregateStage",
          "LBJ-processor-aggregate-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.WORKER_LOCAL),
          "groups the generated stages of a hash or simple aggregate sink: its group key hashing"
              + " and each DISTINCT aggregate's argument hashing");

  /** KeyHashSchema. */
  public static final SupportEntry KEY_HASH_SCHEMA =
      implemented(
          "processor",
          "KeyHashSchema",
          "LBJ-processor-key-hash-schema",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "names the key schema of an operator that hashes keys per batch, for a code generation"
              + " backend that lowers its generated key hash stage");

  /** OperatorStageBinding. */
  public static final SupportEntry OPERATOR_STAGE_BINDING =
      implemented(
          "processor",
          "OperatorStageBinding",
          "LBJ-processor-operator-stage-binding",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "binds one operator's generated stage for an execution: the stage a worker adopts at a"
              + " morsel boundary and the measured-time trigger of adaptive mode");

  /** TopKStage. */
  public static final SupportEntry TOP_K_STAGE =
      implemented(
          "processor",
          "TopKStage",
          "LBJ-processor-top-k-stage",
          Set.of(StateOwnership.WORKER_LOCAL),
          "the generated leading-key pre-filter and order-key encoding of one top-k sink,"
              + " built only when the opt-in optimizer rule GeneratedTopK marks it");

  /** OrderKeySchema. */
  public static final SupportEntry ORDER_KEY_SCHEMA =
      implemented(
          "processor",
          "OrderKeySchema",
          "LBJ-processor-order-key-schema",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the order-key schema of a top-k sink, read by a code generation backend");

  /** FusedUpdate. */
  public static final SupportEntry FUSED_UPDATE =
      implemented(
          "processor",
          "FusedUpdate",
          "LBJ-processor-fused-update",
          Set.of(StateOwnership.WORKER_LOCAL),
          "the generated update of an aggregate sink whose arguments the region feeding it"
              + " computes inside the update loop, handed from the region's worker state to the"
              + " sink and active while the region runs generated");

  /** StageBindings. */
  public static final SupportEntry STAGE_BINDINGS =
      implemented(
          "processor",
          "StageBindings",
          "LBJ-processor-stage-bindings",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "the region stages of one execution by first operator ID, fixed per execution or per"
              + " worker and morsel in adaptive mode, and every region's code generation status,"
              + " compile time, and queue wait for the profile");

  /** RegionStatusSource. */
  public static final SupportEntry REGION_STATUS_SOURCE =
      implemented(
          "processor",
          "RegionStatusSource",
          "LBJ-processor-region-status-source",
          Set.of(),
          "the live status, compile time, and queue wait of one adaptive region, read once when"
              + " production ends to overwrite its execution-start report");

  /** Task. */
  public static final SupportEntry TASK =
      implemented(
          "processor",
          "Task",
          "LBJ-processor-task",
          Set.of(StateOwnership.WORKER_LOCAL),
          "one pipeline execution: shared states, bounded workers, first-error cancellation,"
              + " bounded joins, finalize once after every combine; early completion by a limit"
              + " or a distinct cap is not a failure: workers end normally, combine, and the"
              + " pipeline finalizes once");

  /** TaskScheduler. */
  public static final SupportEntry TASK_SCHEDULER =
      implemented(
          "processor",
          "TaskScheduler",
          "LBJ-processor-task-scheduler",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "fixed pool of named platform daemon worker threads with a bounded close");

  /** QueryProcessor. */
  public static final SupportEntry QUERY_PROCESSOR =
      implemented(
          "processor",
          "QueryProcessor",
          "LBJ-processor-query-processor",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "serial dependency-ordered pipelines below the root on the caller, then a streamed root"
              + " pipeline; shared-state cleanup on every path by the thread that ends production");

  /** ExecutionOptions. */
  public static final SupportEntry EXECUTION_OPTIONS =
      implemented(
          "processor",
          "ExecutionOptions",
          "LBJ-processor-execution-options",
          Set.of(),
          "worker count with finite query and join timeouts; defaults of available processors, ten"
              + " minutes, and thirty seconds; hash-table chunk shift in [8, 46] and partition bits"
              + " in [0, 8] (default 16 partitions), direct-join settings, the vector internal-ID"
              + " hash switch, on by default only on the measured machine, and the aggregate"
              + " worker directory of 2^4-2^22 slots (default 2^16)");

  /** ExecutionContext. */
  public static final SupportEntry EXECUTION_CONTEXT =
      implemented(
          "processor",
          "ExecutionContext",
          "LBJ-processor-execution-context",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "snapshot, governor, query scope, shared states by operator ID, first error, cancellation"
              + " flag, and profile of one execution");

  /** WorkerContext. */
  public static final SupportEntry WORKER_CONTEXT =
      implemented(
          "processor",
          "WorkerContext",
          "LBJ-processor-worker-context",
          Set.of(StateOwnership.WORKER_LOCAL),
          "worker scope, reused per-task result set, profile counters with per-batch"
              + " cancellation checks, and a worker-local morsel count an operator above a source"
              + " reads to detect a morsel boundary");

  /** OperatorLocalState. */
  public static final SupportEntry OPERATOR_LOCAL_STATE =
      implemented(
          "processor",
          "OperatorLocalState",
          "LBJ-processor-operator-local-state",
          Set.of(StateOwnership.WORKER_LOCAL),
          "per-worker executable operator instance pulled through getNextTuple with idempotent"
              + " close");

  /** OperatorSharedState. */
  public static final SupportEntry OPERATOR_SHARED_STATE =
      implemented(
          "processor",
          "OperatorSharedState",
          "LBJ-processor-operator-shared-state",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "per-execution shared state created before a pipeline's workers and finalized once from"
              + " source to sink");

  /** Sink. */
  public static final SupportEntry SINK =
      implemented(
          "processor",
          "Sink",
          "LBJ-processor-sink",
          Set.of(StateOwnership.WORKER_LOCAL),
          "pipeline-ending instance with execute and combine");

  /** OperatorProfile. */
  public static final SupportEntry OPERATOR_PROFILE =
      implemented(
          "processor",
          "OperatorProfile",
          "LBJ-processor-operator-profile",
          Set.of(StateOwnership.WORKER_LOCAL),
          "worker-local primitive counters per metric and operator, merged after the join");

  /** QueryProfile. */
  public static final SupportEntry QUERY_PROFILE =
      implemented(
          "processor",
          "QueryProfile",
          "LBJ-processor-query-profile",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "per-operator times, rows, morsels, expansions, flattened rows, storage bytes, copies,"
              + " index mode, scalar/SIMD rows, generated-region vector, scalar-selected and"
              + " island rows, region code generation status and compile time,"
              + " cancellation checks, early completions and early-completion stops;"
              + " per-pipeline wall and CPU time and memory high-water");

  /** ResultBatch. */
  public static final SupportEntry RESULT_BATCH =
      implemented(
          "processor",
          "ResultBatch",
          "LBJ-processor-result-batch",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "at most 16,384 flat result rows owning their own buffers, string offsets from zero, with"
              + " typed column accessors and complete column types; internally constructed nested"
              + " list, fixed-size list, struct, and dense-union columns publish their canonical"
              + " value trees by transactional zero-copy retains; readable after its stream and"
              + " database closed, until closed");

  /** ResultHolder. */
  public static final SupportEntry RESULT_HOLDER =
      implemented(
          "processor",
          "ResultHolder",
          "LBJ-processor-result-holder",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "a result's governor and RESULT scope, closed by the last of its production, batch, and"
              + " consumer tokens");

  /** ResultFormat. */
  public static final SupportEntry RESULT_FORMAT =
      implemented(
          "processor",
          "ResultFormat",
          "LBJ-processor-result-format",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the result-format extension interface: a named format that checks the result columns"
              + " before a query runs and opens one writer per root worker; the built-in Arrow"
              + " format and plugin formats implement it, registered per database and selected per"
              + " connection");

  /** ResultWriter. */
  public static final SupportEntry RESULT_WRITER =
      implemented(
          "processor",
          "ResultWriter",
          "LBJ-processor-result-writer",
          Set.of(StateOwnership.WORKER_LOCAL),
          "one root worker's writer: appends blocks of expanded rows over borrowed column views and"
              + " positions, reports its room and fullness, and hands its units over");

  /** ResultUnit. */
  public static final SupportEntry RESULT_UNIT =
      implemented(
          "processor",
          "ResultUnit",
          "LBJ-processor-result-unit",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one handed-over unit of a result format, owned by the consumer until closed; valid after"
              + " its stream and database closed");

  /** ResultContext. */
  public static final SupportEntry RESULT_CONTEXT =
      implemented(
          "processor",
          "ResultContext",
          "LBJ-processor-result-context",
          Set.of(StateOwnership.WORKER_LOCAL),
          "what a result writer may use: the column names and types, the vector capacity, and"
              + " leases of the result's memory");

  /** ResultLease. */
  public static final SupportEntry RESULT_LEASE =
      implemented(
          "processor",
          "ResultLease",
          "LBJ-processor-result-lease",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "bytes reserved under a result's governor with a holder token, so a plugin unit keeps the"
              + " result's memory open until it closes");

  /** ArrowResultFormat. */
  public static final SupportEntry ARROW_RESULT_FORMAT =
      implemented(
          "processor",
          "ArrowResultFormat",
          "LBJ-processor-arrow-result-format",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the built-in default result format `arrow`: result batches of at most 16,384 rows or 8"
              + " MiB of one string column, opened only on the engine's own result context; the"
              + " registered instance checks columns with the Arrow export mapping");

  /** ResultStream. */
  public static final SupportEntry RESULT_STREAM =
      implemented(
          "processor",
          "ResultStream",
          "LBJ-processor-result-stream",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "forward-only single-consumer stream of result batches through a bounded hand-off with"
              + " parked workers, waits bounded by the query deadline during production,"
              + " first-error end, and cancelling close bounded by the join timeout");

  /** QueryExecutionException. */
  public static final SupportEntry QUERY_EXECUTION_EXCEPTION =
      implemented(
          "processor",
          "QueryExecutionException",
          "LBJ-processor-execution-failed",
          Set.of(),
          "first worker failure with operator and pipeline IDs, the stable memory-limit diagnostic"
              + " LBJ-processor-memory-limit, the stable spill diagnostic"
              + " LBJ-processor-spill-failed, the stable admission diagnostic"
              + " LBJ-processor-admission-timeout, or the stable cancellation diagnostic"
              + " LBJ-processor-execution-cancelled");

  /** ExecutionTimeoutException. */
  public static final SupportEntry EXECUTION_TIMEOUT_EXCEPTION =
      implemented(
          "processor",
          "ExecutionTimeoutException",
          "LBJ-processor-execution-timeout",
          Set.of(),
          "query deadline, naming the pipeline; a join timeout after cancellation is suppressed"
              + " behind the execution's first error and fails only a stream close");

  /** ScanNodeTable. */
  public static final SupportEntry SCAN_NODE_TABLE =
      partial(
          "processor",
          "ScanNodeTable",
          "LBJ-processor-scan-node-table",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "node-group and aligned sub-group morsels with exact-once coverage, pushed INT64/DATE"
              + " comparisons and string equality as storage predicates, semi-mask morsel skips and"
              + " row intersection, non-empty batches only; in a multi-table scan a property"
              + " some tables lack reads as null from them, as native INVALID_COLUMN_ID, and one"
              + " they store with different physical types is unsupported (no per-table cast); a"
              + " primary-key equality over several tables reads only the window of each table's"
              + " index lookup");

  /** PrimaryKeyScanNodeTable. */
  public static final SupportEntry PRIMARY_KEY_SCAN_NODE_TABLE =
      partial(
          "processor",
          "PrimaryKeyScanNodeTable",
          "LBJ-processor-primary-key-scan-node-table",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one-morsel single-table primary-key lookup emitting at most one flat internal ID and"
              + " reporting the NATIVE or REBUILT mode; property lookups and multi-table lookups"
              + " are not mapped");

  /** QueryPrimaryKeyLookup. */
  public static final SupportEntry QUERY_PRIMARY_KEY_LOOKUP =
      implemented(
          "processor",
          "QueryPrimaryKeyLookup",
          "LBJ-processor-query-primary-key-lookup",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "streaming primary-key lookup join resolving each flat outer row's node internal ID"
              + " directly to its offset with table-ID, bounds, and visibility checks and no index"
              + " probe, reading the node's remaining properties into reused output vectors");

  /** TableFunctionCall. */
  public static final SupportEntry TABLE_FUNCTION_CALL =
      implemented(
          "processor",
          "TableFunctionCall",
          "LBJ-processor-table-function-call",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one worker emitting the rows the binder computed for a catalog table function, at"
              + " most a chunk's capacity per batch, into worker-owned vectors");

  /** DummyScan. */
  public static final SupportEntry DUMMY_SCAN =
      implemented(
          "processor",
          "DummyScan",
          "LBJ-processor-dummy-scan",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one batch of one row, once per execution");

  /** EmptyResult. */
  public static final SupportEntry EMPTY_RESULT =
      implemented(
          "processor",
          "EmptyResult",
          "LBJ-processor-empty-result",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "source that never produces a batch");

  /** FactorizedTableScan. */
  public static final SupportEntry FACTORIZED_TABLE_SCAN =
      implemented(
          "processor",
          "FactorizedTableScan",
          "LBJ-processor-factorized-table-scan",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "row ranges of up to the execution vector capacity from a finalized accumulated"
              + " table, written densely when every column goes to one chunk, and one stored"
              + " tuple per batch across the chunks of an accumulate with several payload"
              + " groups, each list whole or in pieces of its chunk's capacity; an expressions"
              + " scan reads some flat columns of a correlated optional leg's outer accumulate,"
              + " and an optional accumulate's scan yields one null row when nothing was"
              + " accumulated; as UNION_ALL_SCAN it reads every UNION arm's table in arm order,"
              + " and a cross product reads its build tables through it for every probe batch");

  /** ScanRelTable. */
  public static final SupportEntry SCAN_REL_TABLE =
      partial(
          "processor",
          "ScanRelTable",
          "LBJ-processor-scan-rel-table",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "forward, backward, and both-direction CSR extend with continuation across batches,"
              + " empty-batch skipping, packed slices, semi-mask neighbor filtering, and no"
              + " neighbours for a null bound node; no native"
              + " source-mode fusion, and every needed direction must be stored; over several"
              + " relationship tables a property some of them lack reads as null from them");

  /** Filter. */
  public static final SupportEntry FILTER =
      implemented(
          "processor",
          "Filter",
          "LBJ-processor-filter",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "in-place selection refinement through worker-local scalar evaluators, bitmasks kept as"
              + " bitmasks");

  /** NodeLabelFilter. */
  public static final SupportEntry NODE_LABEL_FILTER =
      implemented(
          "processor",
          "NodeLabelFilter",
          "LBJ-processor-node-label-filter",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "in-place selection refinement by internal-ID table");

  /** Projection. */
  public static final SupportEntry PROJECTION =
      implemented(
          "processor",
          "Projection",
          "LBJ-processor-projection",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "scalar evaluation installed at data positions without copies; out-of-scope groups folded"
              + " into the multiplicity");

  /** Flatten. */
  public static final SupportEntry FLATTEN =
      implemented(
          "processor",
          "Flatten",
          "LBJ-processor-flatten",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one selected position per output on the same row domain, child selection saved and"
              + " restored, no copies");

  /** Skip. */
  public static final SupportEntry SKIP =
      implemented(
          "processor",
          "Skip",
          "LBJ-processor-skip",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "shared atomic counter with an exact total across workers and in-place boundary"
              + " trimming");

  /** SavedSelection. */
  public static final SupportEntry SAVED_SELECTION =
      implemented(
          "processor",
          "SavedSelection",
          "LBJ-processor-saved-selection",
          Set.of(StateOwnership.WORKER_LOCAL),
          "worker-local reusable copy of one chunk's selection form, domain, and positions,"
              + " restored before the next pull; ALL saves in O(1), INDEXED and BITMASK copy the"
              + " selected positions and words");

  /** Limit. */
  public static final SupportEntry LIMIT =
      implemented(
          "processor",
          "Limit",
          "LBJ-processor-limit",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "shared atomic counter with an exact total across workers and in-place truncation of the"
              + " overshooting batch; a satisfied limit completes its pipeline's input for every"
              + " worker at the next batch or morsel, while operators above it drain (native"
              + " stops only the worker that sees the limit: an execution-only divergence)");

  /** MultiplicityReducer. */
  public static final SupportEntry MULTIPLICITY_REDUCER =
      implemented(
          "processor",
          "MultiplicityReducer",
          "LBJ-processor-multiplicity-reducer",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "re-emits each batch multiplicity times with multiplicity one");

  /** ResultCollector. */
  public static final SupportEntry RESULT_COLLECTOR =
      partial(
          "processor",
          "ResultCollector",
          "LBJ-processor-result-collector",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "worker-local flat tables of fixed-width, Boolean, string, and internal-ID columns"
              + " expanding factorized tuples times multiplicity, combined by worker index and"
              + " finalized once; query-admitted LIST and ARRAY columns, and internally typed"
              + " nested columns, are gathered once into canonical result storage with descendant"
              + " copy bytes counted; other column types are not collected");

  /** Deferred physical contract SecondaryIndexScan. */
  public static final SupportEntry SECONDARY_INDEX_SCAN =
      partial(
          "processor",
          "SecondaryIndexScan",
          "LBJ-processor-secondary-index-scan",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one-morsel single-table equality scan of a non-primary ART index, native"
              + " SECONDARY_INDEX_SCAN, emitting every visible row with the key in ascending offset"
              + " order and reporting the NATIVE or REBUILT mode; range scans and other index types"
              + " are not mapped");

  /**
   * FactorizedAccumulate: a regular accumulate with unflat payloads maps, and so does an unmarked
   * optional one; payloads in several groups are stored as factorized tuples; a marked accumulate
   * is not representable.
   */
  public static final SupportEntry FACTORIZED_ACCUMULATE =
      partial(
          "processor",
          "FactorizedAccumulate",
          "LBJ-processor-accumulate-factorized",
          Set.of(),
          "regular and unmarked optional accumulates with payloads in flat, single-state or"
              + " unflat groups: one group stored as its selected rows, several groups as one"
              + " factorized tuple per input batch with each unflat group's rows as one list,"
              + " repeated per multiplicity; an optional one yields one null row over empty input;"
              + " marked accumulates are not mapped");

  /** Unwind: native UNWIND over one list per input tuple. */
  public static final SupportEntry UNWIND =
      partial(
          "processor",
          "Unwind",
          "LBJ-processor-unwind",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.WORKER_LOCAL),
          "the elements of one flat list per input tuple into a new unflat chunk, at most the"
              + " chunk capacity per batch, a null or empty list emitting nothing; element types"
              + " without a vector layout are not mapped");

  /** HashJoin: the inner and left hash join behind the build sink and the probe operator. */
  public static final SupportEntry HASH_JOIN =
      partial(
          "processor",
          "HashJoin",
          "LBJ-processor-hash-join",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "inner, left, mark and count equi-joins on node internal-ID keys, and left, mark and"
              + " count equi-joins on scalar value keys of one type from optional legs and"
              + " subqueries correlated through a property, over the shared hash table: a"
              + " hash-partitioned build merged per partition without copies, 64-bit entry"
              + " references, a direct-address or per-partition tag-filtered chained table chosen"
              + " once from exact build facts, first-match unflat and one-match-per-batch flat"
              + " probes, list payload groups restored unflat, and a flat left probe that"
              + " null-extends unmatched, null-keyed and empty-build probe tuples, a mark probe"
              + " writing a non-null BOOL mark per flat tuple or per selected unflat position"
              + " (false for a null key), and a flat count probe writing 0 for an unmatched tuple;"
              + " with a spill directory each build worker's partitions are a spillable consumer"
              + " whose sealed runs (list payload groups included, chain links rebuilt) spill as"
              + " Arrow IPC, and the probe plans passes from measured run bytes: below a sink over"
              + " a repeatable source with no LIMIT or SKIP under the probe the pipeline runs once"
              + " per group of partitions or sub-partition, each probe tuple decided in one pass"
              + " and null keys in the first; any other probe, including one in the root pipeline,"
              + " reads its whole table back and fails with LBJ-processor-memory-limit when it does"
              + " not fit; value keys are hashed and compared one probe tuple at a time, without"
              + " generated key hash stages or run heads; inner joins on value keys, nested or"
              + " mismatched value keys, and node IDs typed as values are not mapped");

  /** HashTable: the one off-heap, hash-partitioned hash table of the processor. */
  public static final SupportEntry HASH_TABLE =
      implemented(
          "processor",
          "HashTable",
          "LBJ-processor-hash-table",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.WORKER_LOCAL),
          "keys of one or more BOOL, INT8-INT64, UINT8-UINT64, INT128, UINT128, DECIMAL (as"
              + " the key type of its physical width), FLOAT, DOUBLE, STRING, or INTERNAL_ID"
              + " columns hashed and compared natively, nulls skipped or equal;"
              + " per-worker partitions chosen by hash bits merged per partition without copies;"
              + " Arrow-layout key, payload, and list columns, 64-bit entry references, zeroed"
              + " per-entry state as one column array per chunk, partitions released independently;"
              + " insert-or-find through a fixed worker directory whose resets seal runs, published"
              + " per partition without merging; grouping, DISTINCT, and COUNT(DISTINCT) keys of"
              + " complete LIST, ARRAY, STRUCT, MAP, and dense UNION types over those leaves"
              + " (non-empty structs, no graph types) hash and compare with native nested semantics"
              + " through the shared nested owner, a null union and a valid union with a null"
              + " member being different keys; another key type fails at construction");

  /** SemiMasker: the node-key semi masker of sideways information passing. */
  public static final SupportEntry SEMI_MASKER =
      partial(
          "processor",
          "SemiMasker",
          "LBJ-processor-semi-masker",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "node-key maskers of node-scan, extension, and recursive-extend targets, and"
              + " node-ID-list maskers of path-property build scans (path node IDs plus bound and"
              + " neighbour IDs): per-worker bitmaps merged by union at finalize, mask edges"
              + " ordering every producer pipeline before its consumers; path keys and GDS targets"
              + " are not mapped");

  /** Worst-case optimal intersection over sorted neighbour lists. */
  public static final SupportEntry INTERSECT =
      implemented(
          "processor",
          "Intersect",
          "LBJ-processor-intersect",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "one intersect build per key on the hash-join build, each build tuple's intersect-node"
              + " IDs sorted by table ID and offset; a probe over flat keys that intersects every"
              + " combination of build tuples smallest list first by galloping search, emitting"
              + " every pair of equal IDs (parallel edges give n x m rows, where native v0.22.1"
              + " pairs them one to one), at most one vector per batch, resumable; builds spill"
              + " as join builds and are read back whole, never in probe passes");

  /** Deferred physical contract CrossProduct. */
  public static final SupportEntry CROSS_PRODUCT =
      implemented(
          "processor",
          "CrossProduct",
          "LBJ-processor-cross-product",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "regular and optional cross products: the build side collected once into the"
              + " execution's tables, as factorized tuples when its columns lie in several groups,"
              + " and read back whole for every probe batch through a worker-local cursor; an"
              + " optional one yields a row of nulls over an empty build");

  /** Aggregate: native HashAggregate and SimpleAggregate with their finalize and scan operators. */
  public static final SupportEntry AGGREGATE =
      implemented(
          "processor",
          "Aggregate",
          "LBJ-processor-aggregate",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "grouped (HashAggregate, HashAggregateScan) and ungrouped (SimpleAggregate,"
              + " SimpleAggregateScan) COUNT (DECIMAL included), COUNT(*), SUM over every integer"
              + " width, INT128, UINT128 and SERIAL (unsigned inputs as a checked UINT128 sum),"
              + " AVG over every integer width, INT128, UINT128 and SERIAL, SUM and AVG over FLOAT"
              + " and DOUBLE, MIN and MAX over BOOL, every integer width, INT128, UINT128, SERIAL,"
              + " FLOAT, DOUBLE, DATE, and STRING, COLLECT over the same scalar types plus"
              + " INTERVAL, BLOB and UUID (an empty list for no non-null input; elements in the"
              + " group's run store), and the DISTINCT form of each, with"
              + " native result"
              + " types, null and empty-input semantics, and multiplicity over factorized input;"
              + " group keys of the QUERY types with null as one group; a node or relationship"
              + " value grouped by its internal ID is a payload stored once per group, at its first"
              + " insert, through the nested payload store (SCAN-only property leaves included)"
              + " and emitted next to the keys; per-worker bounded"
              + " pre-aggregation directories whose resets seal runs; finalize publishes"
              + " per-partition runs and the result scan merges, emits, and releases one partition"
              + " per morsel; Arrow-layout state columns leased from EXECUTION; SUM overflow fails"
              + " with LBJ-processor-aggregate-overflow; with a spill directory each worker's"
              + " partitions are a spillable consumer whose sealed runs (DISTINCT tables included)"
              + " are written as Arrow IPC and read back at the merge, and a partition larger than"
              + " the merge room merges in passes over sub-partitions of up to 7 levels of 4 hash"
              + " bits; without one, or past the deepest level, memory denial fails"
              + " with LBJ-processor-memory-limit");

  /**
   * Distinct: native HashAggregate without aggregates and its HashAggregateScan, with the
   * pushed-down limit cap.
   */
  public static final SupportEntry DISTINCT =
      implemented(
          "processor",
          "Distinct",
          "LBJ-processor-distinct",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "RETURN DISTINCT as a hash aggregate (HashAggregate, HashAggregateScan) with the"
              + " distinct keys and no aggregates; keys of the QUERY types, single or multi-column,"
              + " with null equal to null; a node or relationship value keys on its internal ID and"
              + " is carried as that key's payload; multiplicity ignored over factorized input; a"
              + " pushed-down SKIP/LIMIT caps each worker at skip + limit distinct entries since"
              + " its directory's last reset, after which that worker completes the pipeline and"
              + " every worker stops pulling its input at its next batch or morsel, and the limit"
              + " above selects the rows; limit 0 records no cap; with a spill directory its"
              + " state spills and merges as the grouped aggregate's does; without"
              + " one, memory denial fails with LBJ-processor-memory-limit");

  /**
   * Order-by: native OrderBy, OrderByMerge, and OrderByScan, or TopK and TopKScan, as one sink and
   * one result scan.
   */
  public static final SupportEntry ORDER_BY =
      implemented(
          "processor",
          "OrderBy",
          "LBJ-processor-order-by",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL),
          "ORDER BY without a limit as a full sort (ORDER_BY, ORDER_BY_SCAN) and with one as a"
              + " top-k (TOP_K, TOP_K_SCAN); keys of BOOL, every integer width, INT128 and UINT128"
              + " (17-byte keys, high word first), DECIMAL (as the integer of its physical width),"
              + " SERIAL, FLOAT and DOUBLE (the Double.compare total order: -0.0 before 0.0, every"
              + " NaN after +inf; beyond native), DATE, and STRING, ascending or descending, in"
              + " byte-comparable records with native null placement (last ascending, first"
              + " descending) and full comparison of strings longer than 12 bytes; ties in any"
              + " order, deterministic with one worker; SKIP and LIMIT count result rows after"
              + " factorization and multiplicity, at the top-k or, when skip + limit overflows, at"
              + " the full sort's scan; unflat payload groups stay factorized and multiplicity is a"
              + " row weight; nested list, fixed-size list, struct, map, and dense-union payloads"
              + " move through the shared nested storage while nested keys fail at bind with"
              + " native's Cannot order by message; per-worker sorted runs in Arrow-layout columns"
              + " leased from EXECUTION, LSD radix sorted, merged by a single-threaded scan; top-k"
              + " state bounded by max(10240, 2 x (skip + limit)) rows per worker with a boundary"
              + " filter; LIMIT 0 stores nothing; with a spill directory a full sort's workers,"
              + " and a top-k's when 2 x (skip + limit) passes 5 vectors of rows, seal sorted"
              + " runs (a top-k its first skip + limit rows) into physically sorted blocks"
              + " written as Arrow IPC, and the scan merges them block by block, in passes when"
              + " their blocks do not fit, while a smaller top-k never spills; without one,"
              + " memory denial fails with LBJ-processor-memory-limit");

  /** RecursiveExtend: the variable-length search of a recursive pattern. */
  public static final SupportEntry RECURSIVE_EXTEND =
      implemented(
          "processor",
          "RecursiveExtend",
          "LBJ-processor-recursive-extend",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.EXECUTION_GLOBAL),
          "variable-length walk, TRAIL and ACYCLIC patterns, with path tracking for directed"
              + " patterns whose path value is used: each row also carries the path's intermediate"
              + " node IDs and relationship IDs, enumerated through parent recording; SHORTEST and"
              + " ALL SHORTEST over first-visit parent records, a node predicate tested on the"
              + " intermediate nodes during the search; WSHORTEST and ALL WSHORTEST through the"
              + " weighted shortest search, with the cost column");

  /** PathPropertyProbe: the recursive relationship's value over a tracking extend. */
  public static final SupportEntry PATH_PROPERTY_PROBE =
      implemented(
          "processor",
          "PathPropertyProbe",
          "LBJ-processor-path-property-probe",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.WORKER_LOCAL),
          "RECURSIVE_REL values of directed patterns: element _ID from the tracking extend,"
              + " _LABEL by table ID, stored _SRC/_DST, and properties gathered from ID-keyed node"
              + " and relationship hash-join build sides, elements left to right in the pattern; a"
              + " missing build row is an invariant failure");

  /** CountExtendChain: native's per-offset path count of a linear chain. */
  public static final SupportEntry COUNT_EXTEND_CHAIN =
      implemented(
          "processor",
          "CountExtendChain",
          "LBJ-processor-count-extend-chain",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.EXECUTION_GLOBAL),
          "keyless COUNT(*) of a linear chain of two or more single-table hops: per-offset path"
              + " counts propagated backward from the chain's far end, each hop parallel by"
              + " from-table offsets, every edge read once; a count outside INT64 fails");

  /** CountAntiEdgeChain: native's LSQB q9 count arithmetic. */
  public static final SupportEntry COUNT_ANTI_EDGE_CHAIN =
      implemented(
          "processor",
          "CountAntiEdgeChain",
          "LBJ-processor-count-anti-edge-chain",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.EXECUTION_GLOBAL),
          "keyless COUNT(*) of a two-hop chain over one relationship with that relationship"
              + " negated between its ends, an internal-ID inequality of the ends, and a suffix"
              + " chain: native's T - S - A arithmetic over leased CSR copies, without native's"
              + " double subtraction at self-loops; a count outside INT64 fails");

  /** CountRelTable: native's direct relationship-table count. */
  public static final SupportEntry COUNT_REL_TABLE =
      implemented(
          "processor",
          "CountRelTable",
          "LBJ-processor-count-rel-table",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.EXECUTION_GLOBAL),
          "keyless COUNT(*) or COUNT(rel._ID) of one unfiltered extension from a property-free"
              + " node scan: the sum of the bound nodes' visible degrees over the relationship"
              + " tables whose ends the pattern binds, read from CSR list lengths, parallel by"
              + " bound offsets; a count outside INT64 fails");

  /** The named physical-operator vocabulary with explicit stable codes. */
  public static final SupportEntry PHYSICAL_OPERATOR_KIND =
      implemented(
          "processor",
          "PhysicalOperatorKind",
          "LBJ-processor-physical-operator-kind",
          Set.of(),
          "explicit stable codes 10-60; the six named kinds stay visible physical operators, not "
              + "generated-stage operations");

  private ProcessorContracts() {}

  /** Every {@code processor} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        CONSTANT_EXPRESSION_EVALUATOR,
        RESULT_SET,
        RESULT_SET_POOL,
        STAGE_BACKEND,
        RETAINED_CHUNKS,
        POOLED_RESULT,
        PHYSICAL_OPERATOR,
        PHYSICAL_OPERATOR_TYPE,
        PHYSICAL_PLAN,
        PHYSICAL_MAPPER,
        EXPRESSION_MAPPER,
        RESULT_SET_DESCRIPTOR,
        STORAGE_VIEW,
        PIPELINE,
        EXPRESSION_STAGE_REGION,
        REGION_STAGE,
        SCAN_PREDICATE_KERNEL,
        PREDICATE_SCAN,
        OPERATOR_STAGE,
        KEY_HASH_STAGE,
        KEY_HASH_SCHEMA,
        AGGREGATE_STAGE,
        AGGREGATE_STEP,
        OPERATOR_STAGE_BINDING,
        FUSED_UPDATE,
        TOP_K_STAGE,
        ORDER_KEY_SCHEMA,
        STAGE_BINDINGS,
        REGION_STATUS_SOURCE,
        TASK,
        TASK_SCHEDULER,
        QUERY_PROCESSOR,
        EXECUTION_OPTIONS,
        EXECUTION_CONTEXT,
        WORKER_CONTEXT,
        OPERATOR_LOCAL_STATE,
        OPERATOR_SHARED_STATE,
        SINK,
        OPERATOR_PROFILE,
        QUERY_PROFILE,
        RESULT_BATCH,
        RESULT_HOLDER,
        RESULT_STREAM,
        RESULT_FORMAT,
        RESULT_WRITER,
        RESULT_UNIT,
        RESULT_CONTEXT,
        RESULT_LEASE,
        ARROW_RESULT_FORMAT,
        QUERY_EXECUTION_EXCEPTION,
        EXECUTION_TIMEOUT_EXCEPTION,
        SCAN_NODE_TABLE,
        PRIMARY_KEY_SCAN_NODE_TABLE,
        QUERY_PRIMARY_KEY_LOOKUP,
        DUMMY_SCAN,
        TABLE_FUNCTION_CALL,
        EMPTY_RESULT,
        FACTORIZED_TABLE_SCAN,
        SCAN_REL_TABLE,
        FILTER,
        NODE_LABEL_FILTER,
        PROJECTION,
        FLATTEN,
        SKIP,
        SAVED_SELECTION,
        LIMIT,
        MULTIPLICITY_REDUCER,
        RESULT_COLLECTOR,
        SECONDARY_INDEX_SCAN,
        FACTORIZED_ACCUMULATE,
        UNWIND,
        HASH_JOIN,
        HASH_TABLE,
        SEMI_MASKER,
        INTERSECT,
        CROSS_PRODUCT,
        AGGREGATE,
        DISTINCT,
        ORDER_BY,
        RECURSIVE_EXTEND,
        PATH_PROPERTY_PROBE,
        COUNT_EXTEND_CHAIN,
        COUNT_ANTI_EDGE_CHAIN,
        COUNT_REL_TABLE,
        PHYSICAL_OPERATOR_KIND);
  }
}
