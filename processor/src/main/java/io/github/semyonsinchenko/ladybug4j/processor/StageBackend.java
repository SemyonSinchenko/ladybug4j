package io.github.semyonsinchenko.ladybug4j.processor;

import java.time.Duration;
import java.util.Map;

/**
 * The execution backend that lowers a physical plan's regions and operators into generated stages.
 * Lowering changes nothing of the plan: a region or operator without a stage runs on its operators.
 * The {@code codegen} module implements it; {@link #INTERPRETER} binds no stage and is the backend
 * when that module is absent or code generation is off.
 *
 * <p>Lifetime: one database ({@code EXECUTION_GLOBAL}); thread-safe.
 */
public interface StageBackend {

  /** The backend without code generation: every region and operator runs interpreted. */
  StageBackend INTERPRETER = plan -> Prepared.NONE;

  /** Lowers {@code plan}; never fails for a region that cannot be generated. */
  Prepared prepare(PhysicalPlan plan);

  /**
   * Stops background compilation and waits up to {@code timeout} for it; returns whether it
   * stopped.
   */
  default boolean close(Duration timeout) {
    return true;
  }

  /** The stages of one prepared statement, shared by its executions. */
  interface Prepared {

    /** No stage: the interpreter's statements. */
    Prepared NONE =
        new Prepared() {
          @Override
          public StageBindings bindingsForExecution() {
            return StageBindings.NONE;
          }

          @Override
          public Map<Integer, String> regionStatus() {
            return Map.of();
          }

          @Override
          public String explain() {
            return "code generation is not available\n";
          }
        };

    /** Lets a cancelled execution give up the compilations it waits for; none by default. */
    default void attachExecutor(ExecutionContext context) {}

    /** The bindings of the execution that is starting; may compile first. */
    StageBindings bindingsForExecution();

    /**
     * Each region's status by its first operator ID: {@code GENERATED}, {@code NOT_COMPILED}, or a
     * fallback reason.
     */
    Map<Integer, String> regionStatus();

    /** The code generation report of the statement. */
    String explain();
  }
}
