package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * A compiled stage of one variant. {@link #run} evaluates one batch: a {@code FILTER} writes the
 * selected positions into the output and returns their count, a {@code PROJECT} writes the output
 * column and returns 0, a {@code COUNT} returns its count. It throws {@link EvaluationException}
 * after the batch when any node failed. Steady-state calls allocate nothing.
 */
public interface Evaluator {
  int run(Batch batch, Output output);
}
