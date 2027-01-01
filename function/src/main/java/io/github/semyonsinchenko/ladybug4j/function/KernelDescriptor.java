package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBodies;
import io.github.semyonsinchenko.ladybug4j.function.kernel.KernelBody;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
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
 * <p>An {@code INT128}, {@code UINT128} or {@code INTERVAL} input is two {@code long} arguments,
 * low word first. An output of one of these types names a pair of definitions: {@code
 * definition()}'s method with the suffix {@code Low}, and with the suffix {@code High}, which takes
 * the error sink when the kernel can fail.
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

  /** The reason every plugin kernel gives for not being fused. */
  public static final String PLUGIN_UNFUSABLE = "a plugin function runs only in its plugin kernel";

  /**
   * The descriptor of a plugin overload's generic kernel: no named definition, null in null out,
   * fallible, never fused.
   */
  public static KernelDescriptor plugin(
      List<PhysicalTypeId> inputTypes, PhysicalTypeId outputType) {
    return new KernelDescriptor(
        ScalarImplementation.PLUGIN,
        KernelMethod.NONE,
        inputTypes,
        outputType,
        NullRule.PROPAGATE,
        ErrorBehavior.RUNTIME,
        SideEffect.NONE,
        VectorCapability.SCALAR_ONLY,
        1,
        1,
        1,
        PLUGIN_UNFUSABLE,
        "plugin",
        List.of());
  }

  /**
   * Whether the kernel is total: it reports no error behavior, and every body its definition names
   * (both words of a 128-bit output) is total in the {@link KernelBody#total()} sense, which the
   * kernel body extractor decides from the definition's source. Only a total kernel may be
   * evaluated densely over unselected or null fixed-width lanes, whose results are then discarded.
   */
  public boolean total() {
    if (definition.isNone() || errorBehavior != ErrorBehavior.NEVER) {
      return false;
    }
    if (carriesLowWord()) {
      return KernelBodies.body(definition.owner(), definition.method() + "Wide").total();
    }
    if (wideOutput()) {
      KernelBody low = KernelBodies.body(definition.owner(), definition.method() + "Low");
      KernelBody high = KernelBodies.body(definition.owner(), definition.method() + "High");
      return low != null && high != null && low.total() && high.total();
    }
    KernelBody body = KernelBodies.body(definition.owner(), definition.method());
    return body != null && body.total();
  }

  /**
   * Whether every body the definition names (both words of a 128-bit output) is throw-free in the
   * {@link KernelBody#throwFree()} sense: on any input bit pattern it returns a value and at most
   * records a failure in its error sink. A dense loop may then evaluate a fallible kernel on
   * unselected and null lanes too, as long as it discards their failures: it checks the sink once
   * per word and re-runs a word that recorded one over its selected valid lanes only. Every total
   * kernel is throw-free.
   */
  public boolean throwFree() {
    if (definition.isNone()) {
      return false;
    }
    if (carriesLowWord()) {
      return KernelBodies.body(definition.owner(), definition.method() + "Wide").throwFree();
    }
    if (wideOutput()) {
      KernelBody low = KernelBodies.body(definition.owner(), definition.method() + "Low");
      KernelBody high = KernelBodies.body(definition.owner(), definition.method() + "High");
      return low != null && high != null && low.throwFree() && high.throwFree();
    }
    KernelBody body = KernelBodies.body(definition.owner(), definition.method());
    return body != null && body.throwFree();
  }

  /**
   * Whether the definition has a {@code ByMagic} overload: the signed integer divisions and
   * remainders of {@code ArithmeticDefinitions}, whose overload takes the divisor's {@link
   * io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic} reciprocal and shift after
   * its operands, and the {@code INT128} ones of {@code Int128Definitions}, whose overload takes
   * its {@code int128Reciprocal} and {@code int128Shift}; each agrees with the definition on every
   * operand. A stage whose divisor is a constant calls the overload with the reciprocal its
   * constants hold.
   */
  public boolean hasReciprocalDivisorOverload() {
    return (definition.owner().equals("ArithmeticDefinitions")
                && RECIPROCAL_DIVISOR_DEFINITIONS.contains(definition.method())
            || definition.owner().equals("Int128Definitions")
                && RECIPROCAL_INT128_DIVISOR_DEFINITIONS.contains(definition.method()))
        && inputTypes.size() == 2
        && constants.isEmpty();
  }

  /** This kernel with its definition's {@code ByMagic} overload as the definition. */
  public KernelDescriptor reciprocalDivisorOverload() {
    if (!hasReciprocalDivisorOverload()) {
      throw new IllegalStateException(definition.reference() + " has no reciprocal overload");
    }
    return new KernelDescriptor(
        implementation,
        new KernelMethod(definition.owner(), definition.method() + "ByMagic"),
        inputTypes,
        outputType,
        nullRule,
        errorBehavior,
        sideEffect,
        capability,
        costPerRow,
        kernelVersion,
        kernelAbiVersion,
        unfusableReason,
        nativeSource,
        constants);
  }

  private static final java.util.Set<String> RECIPROCAL_DIVISOR_DEFINITIONS =
      java.util.Set.of(
          "divide",
          "modulo",
          "divideInt32",
          "moduloInt32",
          "divideInt16",
          "moduloInt16",
          "divideInt8",
          "moduloInt8");

  private static final java.util.Set<String> RECIPROCAL_INT128_DIVISOR_DEFINITIONS =
      java.util.Set.of("divideInt128", "moduloInt128");

  /**
   * Whether the 128-bit output comes from one {@code Wide} definition, which computes the result
   * once, returns its high word and hands the low word to its error sink ({@code
   * ErrorSink.carryLow}), instead of a {@code Low} and {@code High} pair that computes it per word.
   * A carrying definition is fallible; its failure companion is {@code WideFailure}.
   */
  public boolean carriesLowWord() {
    return wideOutput()
        && KernelBodies.body(definition.owner(), definition.method() + "Wide") != null;
  }

  /** Whether the output is a two-word value, computed by a {@code Low} and {@code High} pair. */
  public boolean wideOutput() {
    return outputType == PhysicalTypeId.INT128
        || outputType == PhysicalTypeId.UINT128
        || outputType == PhysicalTypeId.INTERVAL;
  }
}
