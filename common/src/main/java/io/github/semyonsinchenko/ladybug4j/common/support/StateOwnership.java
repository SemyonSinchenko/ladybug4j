package io.github.semyonsinchenko.ladybug4j.common.support;

/**
 * Lifetime classification of the state a contract participates in. Every public contract records
 * all classifications it uses; an empty set records that the contract owns no state.
 *
 * <ul>
 *   <li>{@code IMMUTABLE_PLAN}: fixed for the lifetime of a plan, configuration, or metadata value.
 *   <li>{@code STATEMENT_RETAINED}: owned by a prepared statement and kept across its executions;
 *       an execution takes it exclusively, and it is released when the statement or the database
 *       closes, or earlier on memory pressure or a failed execution.
 *   <li>{@code EXECUTION_GLOBAL}: lives for one execution or session and is shared across its
 *       workers.
 *   <li>{@code WORKER_LOCAL}: owned by one worker thread for the duration of its task.
 *   <li>{@code BATCH_LOCAL}: lives for one {@code DataChunk} batch.
 *   <li>{@code DURABLE}: outlives the process; backed by database, WAL, or shadow files.
 * </ul>
 */
public enum StateOwnership {
  IMMUTABLE_PLAN,
  STATEMENT_RETAINED,
  EXECUTION_GLOBAL,
  WORKER_LOCAL,
  BATCH_LOCAL,
  DURABLE
}
