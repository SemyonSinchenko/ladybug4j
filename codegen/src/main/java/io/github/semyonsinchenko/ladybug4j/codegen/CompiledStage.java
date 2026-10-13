package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSet;

/**
 * One compiled stage: generated code executing a single evaluator chain against the processor's
 * {@link ResultSet}.
 *
 * <p>Native counterpart: none; {@code codegen} is a deliberate JVM-specific execution backend. A
 * compiled stage borrows the processor {@link ResultSet}, one {@link DataChunk}, and its {@link
 * ValueVector} views directly (the single runtime hierarchy). It owns no buffers, closes nothing,
 * retains nothing, and generated classes contain no static worker or query state. A compilation
 * failure falls back only to a semantically complete scalar implementation and stays visible in
 * diagnostics.
 *
 * <p>Lifetime: the compiled stage is immutable plan state shared read-only across executions
 * ({@code IMMUTABLE_PLAN}); every argument is borrowed only for the call.
 */
public interface CompiledStage {

  /**
   * Executes one evaluator chain against borrowed vector, chunk, and result-set views. The stage
   * never closes or retains any argument.
   */
  void execute(ValueVector valueVector, DataChunk dataChunk, ResultSet resultSet);
}
