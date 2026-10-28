package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.util.List;
import java.util.Objects;

/**
 * The shape of a pipeline's per-worker result set: one chunk descriptor per factorization group of
 * the pipeline sink's input schema, in group order, followed by one descriptor per operator-owned
 * chunk (the one-row flat result of a projection computed only from flat inputs).
 *
 * <p>Native counterpart: {@code ResultSetDescriptor} and {@code DataChunkDescriptor} of {@code
 * src/include/processor/result/result_set_descriptor.h}: one chunk per schema group with its {@code
 * isSingleState} flag and logical types. As in native, only sinks carry a descriptor.
 *
 * <p>Lifetime: immutable plan data ({@code IMMUTABLE_PLAN}).
 */
public record ResultSetDescriptor(List<ChunkDescriptor> chunks) {

  public ResultSetDescriptor {
    chunks = List.copyOf(chunks);
  }

  /**
   * One data chunk: the group's flags, the unique names and logical types of its expressions in
   * vector-slot order, and whether the chunk is owned by an operator instead of the worker.
   */
  public record ChunkDescriptor(
      boolean singleState,
      boolean flat,
      List<String> expressions,
      List<LogicalTypeId> types,
      boolean operatorOwned) {

    public ChunkDescriptor {
      expressions = List.copyOf(expressions);
      types = List.copyOf(types);
      Objects.requireNonNull(expressions);
      if (expressions.size() != types.size()) {
        throw new IllegalArgumentException("one logical type per expression");
      }
    }
  }
}
