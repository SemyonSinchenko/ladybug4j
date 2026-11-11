package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.List;
import java.util.Objects;

/**
 * The versioned execution facts of one implemented kernel over fixed physical input types: the
 * scalar implementation, the per-value definition it names, input and output physical types, null
 * rule, error behavior, side effect, vector capability, relative per-row cost, kernel version,
 * kernel ABI version, the reason it cannot be fused (empty when it can), the native source the
 * semantics come from, and the constants the definition takes after its value arguments.
 * Descriptors are the single place the kernel emitter reads these facts from; {@code kernelVersion}
 * changes whenever the kernel's semantics change, so cache keys that include it never reuse code
 * generated for older semantics.
 *
 * <p>An input type of {@link PhysicalTypeId#ANY} accepts every physical type, as the {@code
 * IS_NOT_NULL} overload does.
 *
 * <p>An {@code INT128} or {@code UINT128} input is two {@code long} arguments, low word first. An
 * {@code INT128} or {@code UINT128} output names a pair of definitions: {@code definition()}'s
 * method with the suffix {@code Low}, and with the suffix {@code High}, which takes the error sink
 * when the kernel can fail.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public record KernelDescriptor(
    ScalarImplementation implementation,
    KernelMethod definition,
    List<PhysicalTypeId> inputTypes,
    PhysicalTypeId outputType,
    NullRule nullRule,
    ErrorBehavior errorBehavior,
    SideEffect sideEffect,
    VectorCapability capability,
    int costPerRow,
    int kernelVersion,
    int kernelAbiVersion,
    String unfusableReason,
    String nativeSource,
    List<KernelConstant> constants) {

  public KernelDescriptor {
    Objects.requireNonNull(implementation, "implementation");
    Objects.requireNonNull(definition, "definition");
    inputTypes = List.copyOf(inputTypes);
    Objects.requireNonNull(outputType, "outputType");
    Objects.requireNonNull(nullRule, "nullRule");
    Objects.requireNonNull(errorBehavior, "errorBehavior");
    Objects.requireNonNull(sideEffect, "sideEffect");
    Objects.requireNonNull(capability, "capability");
    Objects.requireNonNull(unfusableReason, "unfusableReason");
    Objects.requireNonNull(nativeSource, "nativeSource");
    constants = List.copyOf(constants);
    if (costPerRow < 1 || kernelVersion < 1 || kernelAbiVersion < 1) {
      throw new IllegalArgumentException(
          "cost, kernel version, and ABI version must be positive: " + implementation);
    }
  }

  /** Whether the output is a 128-bit word pair, computed by a {@code Low} and {@code High} pair. */
  public boolean wideOutput() {
    return outputType == PhysicalTypeId.INT128 || outputType == PhysicalTypeId.UINT128;
  }
}
