package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.List;
import java.util.Objects;

/**
 * The versioned execution facts of one implemented kernel over fixed physical input types: the
 * scalar implementation, input and output physical types, null rule, error behavior, side effect,
 * vector capability, relative per-row cost, kernel version, generated-template ABI version, and the
 * native source the semantics come from. Descriptors are the single place a later code generator
 * reads these facts from; {@code kernelVersion} changes whenever the kernel's semantics change, so
 * cache keys that include it never reuse code generated for older semantics.
 *
 * <p>An input type of {@link PhysicalTypeId#ANY} accepts every physical type, as the {@code
 * IS_NOT_NULL} overload does.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public record KernelDescriptor(
    ScalarImplementation implementation,
    List<PhysicalTypeId> inputTypes,
    PhysicalTypeId outputType,
    NullRule nullRule,
    ErrorBehavior errorBehavior,
    SideEffect sideEffect,
    VectorCapability capability,
    int costPerRow,
    int kernelVersion,
    int templateAbiVersion,
    String nativeSource) {

  public KernelDescriptor {
    Objects.requireNonNull(implementation, "implementation");
    inputTypes = List.copyOf(inputTypes);
    Objects.requireNonNull(outputType, "outputType");
    Objects.requireNonNull(nullRule, "nullRule");
    Objects.requireNonNull(errorBehavior, "errorBehavior");
    Objects.requireNonNull(sideEffect, "sideEffect");
    Objects.requireNonNull(capability, "capability");
    Objects.requireNonNull(nativeSource, "nativeSource");
    if (costPerRow < 1 || kernelVersion < 1 || templateAbiVersion < 1) {
      throw new IllegalArgumentException(
          "cost, kernel version, and ABI version must be positive: " + implementation);
    }
  }
}
