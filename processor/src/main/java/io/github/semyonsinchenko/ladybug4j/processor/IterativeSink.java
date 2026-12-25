package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.processor.recursive.LevelRunner;
import java.util.List;

/** Coordinator-driven standalone dependency pipeline; mutable state belongs to its shared state. */
public interface IterativeSink extends PhysicalOperator {
  void iterate(LevelRunner runner);

  @Override
  default boolean isSource() {
    return true;
  }

  @Override
  default boolean isSink() {
    return true;
  }

  @Override
  default List<PhysicalOperator> children() {
    return List.of();
  }

  @Override
  default OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    throw new IllegalStateException("iterative operator " + id() + " cannot run as a worker chain");
  }
}
