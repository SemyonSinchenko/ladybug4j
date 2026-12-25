package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.PluginHandles;
import io.github.semyonsinchenko.ladybug4j.function.PluginHandles.Lane;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;
import java.lang.invoke.MethodHandle;

/**
 * A plugin aggregate's definitions adapted to {@code long} bits ({@link PluginHandles}): the state
 * {@link AggregateFunction} keeps in its 8-byte value column, the argument read from its vector and
 * the result written to the output vector. A thrown definition fails with a function error naming
 * the function.
 *
 * <p>Lifetime: immutable, owned by its {@link AggregateFunction}.
 */
final class PluginAggregate {

  private final String function;
  private final Lane argument;
  private final Lane result;
  private final MethodHandle initial;
  private final MethodHandle update;
  private final MethodHandle combine;
  private final MethodHandle finish;

  PluginAggregate(
      String function,
      LogicalTypeId argumentType,
      LogicalTypeId returnType,
      AggregateDefinition definition) {
    this.function = function;
    this.argument = Lane.of(function, argumentType);
    this.result = Lane.of(function, returnType);
    Lane state = Lane.of(function, definition.stateType());
    this.initial = PluginHandles.asBits(definition.initial(), new Lane[0], state);
    this.update = PluginHandles.asBits(definition.update(), new Lane[] {state, argument}, state);
    this.combine = PluginHandles.asBits(definition.combine(), new Lane[] {state, state}, state);
    this.finish = PluginHandles.asBits(definition.finish(), new Lane[] {state}, result);
  }

  /** The bits of the argument at {@code position} of {@code view}. */
  long read(VectorView view, int position) {
    return PluginHandles.read(view.data(), view.base() + position, argument);
  }

  /** Writes the result bits {@code bits} to row {@code row} of {@code out}. */
  void write(VectorView out, int row, long bits) {
    PluginHandles.write(out.data(), out.base() + row, result, bits);
  }

  long initial() {
    try {
      return (long) initial.invokeExact();
    } catch (Throwable failure) {
      throw failed(failure);
    }
  }

  /** {@code state} updated with {@code value} once per unit of {@code multiplicity}. */
  long update(long state, long value, long multiplicity) {
    long next = state;
    try {
      for (long unit = 0; unit < multiplicity; unit++) {
        next = (long) update.invokeExact(next, value);
      }
    } catch (Throwable failure) {
      throw failed(failure);
    }
    return next;
  }

  long combine(long into, long from) {
    try {
      return (long) combine.invokeExact(into, from);
    } catch (Throwable failure) {
      throw failed(failure);
    }
  }

  long finish(long state) {
    try {
      return (long) finish.invokeExact(state);
    } catch (Throwable failure) {
      throw failed(failure);
    }
  }

  private RuntimeException failed(Throwable failure) {
    if (failure instanceof Error fatal) {
      throw fatal;
    }
    return FunctionValueException.runtime(function + " failed: " + failure.getMessage());
  }
}
