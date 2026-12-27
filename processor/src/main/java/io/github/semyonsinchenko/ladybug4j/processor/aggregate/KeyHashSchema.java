package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetDescriptor;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinBuild;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The key schema of one operator that hashes keys per batch, read after physical mapping by a code
 * generation backend that lowers a {@link KeyHashStage} for it: a hash aggregate or distinct sink,
 * a hash-join build, or a hash-join probe of one unflat key.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 *
 * @param operatorId the operator's ID, the key of its binding in {@link StageBindings}
 * @param kind which operator hashes
 * @param keys the scalar key type of each key in key order, empty for a simple aggregate, or {@code
 *     null} when a key is nested
 * @param distinctArguments per aggregate of an aggregate sink, the scalar type of a {@code
 *     DISTINCT} aggregate's argument, {@code null} for the others and for a nested argument; empty
 *     for the join kinds
 * @param aggregates the aggregates of an aggregate sink in order, for its generated update; empty
 *     for the join kinds
 * @param fusable per aggregate of an aggregate sink, its argument position when the region feeding
 *     the sink may compute the argument inside the generated update instead of writing it, else
 *     {@code null}; empty for the join kinds. The sink side of the rule: a non-{@code DISTINCT}
 *     aggregate whose argument chunk is the sink's only unflat input chunk, so the update visits
 *     every selected row of it exactly once, and whose position the sink reads for nothing else
 */
public record KeyHashSchema(
    int operatorId,
    Kind kind,
    List<KeyType> keys,
    List<KeyType> distinctArguments,
    List<AggregateStep> aggregates,
    List<DataPos> fusable) {

  /** The operator a key hash stage serves. */
  public enum Kind {
    /** The group keys and {@code DISTINCT} arguments of a hash, distinct or simple aggregate. */
    GROUP_KEYS,
    /** The keys of a hash-join build, all node internal IDs. */
    JOIN_BUILD,
    /** The one unflat internal-ID key of a hash-join probe. */
    JOIN_PROBE
  }

  public KeyHashSchema {
    keys = keys == null ? null : List.copyOf(keys);
    distinctArguments = Collections.unmodifiableList(new ArrayList<>(distinctArguments));
    aggregates = List.copyOf(aggregates);
    fusable = Collections.unmodifiableList(new ArrayList<>(fusable));
  }

  /** A schema without fused arguments. */
  public KeyHashSchema(
      int operatorId,
      Kind kind,
      List<KeyType> keys,
      List<KeyType> distinctArguments,
      List<AggregateStep> aggregates) {
    this(
        operatorId,
        kind,
        keys,
        distinctArguments,
        aggregates,
        Collections.nCopies(aggregates.size(), null));
  }

  /** The key schema of {@code operator}, or {@code null} when it hashes no keys per batch. */
  public static KeyHashSchema of(PhysicalOperator operator) {
    if (operator instanceof HashAggregate aggregate) {
      return new KeyHashSchema(
          aggregate.id(),
          Kind.GROUP_KEYS,
          aggregate.scalarKeyTypes(),
          distinctArguments(aggregate.aggregates()),
          steps(aggregate.aggregates()),
          aggregate.fusableArguments());
    }
    if (operator instanceof SimpleAggregate simple) {
      return new KeyHashSchema(
          simple.id(),
          Kind.GROUP_KEYS,
          List.of(),
          distinctArguments(simple.aggregates()),
          steps(simple.aggregates()),
          simple.fusableArguments());
    }
    // A build keyed on values hashes through the interpreted key shapes.
    if (operator instanceof HashJoinBuild build && build.idKeys()) {
      return new KeyHashSchema(
          build.id(),
          Kind.JOIN_BUILD,
          Collections.nCopies(build.keyCount(), KeyType.INTERNAL_ID),
          List.of(),
          List.of());
    }
    if (operator instanceof HashJoinProbe probe && probe.hashesUnflatKey()) {
      return new KeyHashSchema(
          probe.id(), Kind.JOIN_PROBE, List.of(KeyType.INTERNAL_ID), List.of(), List.of());
    }
    return null;
  }

  /**
   * The {@link #fusable} positions of a sink's {@code aggregates}, given the positions {@code
   * reads} it reads besides arguments (keys and payloads) and its input chunks {@code inputScope}.
   */
  static List<DataPos> fusable(
      AggregateSpec[] aggregates,
      List<DataPos> reads,
      ResultSetDescriptor descriptor,
      int[] inputScope) {
    int unflat = -1;
    int unflatCount = 0;
    for (int position : inputScope) {
      ResultSetDescriptor.ChunkDescriptor chunk = descriptor.chunks().get(position);
      if (!chunk.flat() && !chunk.singleState()) {
        unflat = position;
        unflatCount++;
      }
    }
    List<DataPos> distinctReads = new ArrayList<>(reads);
    for (AggregateSpec aggregate : aggregates) {
      if (aggregate.distinct() && aggregate.argument() != null) {
        distinctReads.add(aggregate.argument());
      }
    }
    List<DataPos> fusable = new ArrayList<>();
    for (AggregateSpec aggregate : aggregates) {
      DataPos argument = aggregate.argument();
      boolean eligible =
          !aggregate.distinct()
              && argument != null
              && unflatCount == 1
              && argument.chunkPosition() == unflat
              && !distinctReads.contains(argument);
      fusable.add(eligible ? argument : null);
    }
    return fusable;
  }

  /** Each aggregate as a generated update sees it. */
  private static List<AggregateStep> steps(AggregateSpec[] aggregates) {
    List<AggregateStep> steps = new ArrayList<>();
    for (AggregateSpec aggregate : aggregates) {
      AggregateFunction function = aggregate.function();
      boolean twoColumns =
          switch (function.kind()) {
            case COUNT_STAR, COUNT -> false;
            case SUM, AVG, MIN, MAX, PLUGIN, COLLECT -> true;
          };
      steps.add(
          new AggregateStep(
              function.kind(),
              function.valueType(),
              function.stateOffset(0),
              twoColumns ? function.stateOffset(1) : -1,
              aggregate.distinct()));
    }
    return steps;
  }

  /** The scalar argument type of each {@code DISTINCT} aggregate, null for the others. */
  private static List<KeyType> distinctArguments(AggregateSpec[] aggregates) {
    List<KeyType> arguments = new ArrayList<>();
    for (AggregateSpec aggregate : aggregates) {
      KeyShape shape =
          aggregate.distinct() && aggregate.argumentType() != null
              ? KeyShape.ofOrNull(aggregate.argumentType())
              : null;
      arguments.add(shape == null || shape.nested() ? null : shape.scalar());
    }
    return arguments;
  }
}
