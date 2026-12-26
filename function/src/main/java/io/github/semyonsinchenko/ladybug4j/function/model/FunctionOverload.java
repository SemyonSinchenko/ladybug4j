package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;
import io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition;
import java.util.List;
import java.util.Objects;

/**
 * One resolved overload of a function descriptor, mirroring a native {@code ScalarFunction} or
 * {@code AggregateFunction} entry of a function set: the native function name (an alias such as
 * {@code DATE} resolves to overloads named {@code TO_DATE}), parameter and return types, the
 * aggregate {@code DISTINCT} flag, and the semantic facts later stages need for legality, folding,
 * scalar evaluation, and code generation. A built-in overload names its {@link
 * ScalarImplementation}; a plugin overload, made by {@link #plugin} or {@link #pluginAggregate},
 * its {@link ScalarDefinition} or {@link AggregateDefinition}.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public record FunctionOverload(
    String name,
    List<LogicalTypeId> parameterTypes,
    LogicalTypeId returnType,
    boolean distinct,
    NullRule nullRule,
    Determinism determinism,
    SideEffect sideEffect,
    ErrorBehavior errorBehavior,
    FunctionImplementation implementation,
    VectorCapability vectorCapability,
    int codegenAbiVersion) {

  /** The generated-code calling convention version every current overload uses. */
  public static final int CODEGEN_ABI_VERSION = 2;

  public FunctionOverload {
    Objects.requireNonNull(name, "name");
    parameterTypes = List.copyOf(parameterTypes);
    Objects.requireNonNull(returnType, "returnType");
    Objects.requireNonNull(nullRule, "nullRule");
    Objects.requireNonNull(determinism, "determinism");
    Objects.requireNonNull(sideEffect, "sideEffect");
    Objects.requireNonNull(errorBehavior, "errorBehavior");
    Objects.requireNonNull(implementation, "implementation");
    Objects.requireNonNull(vectorCapability, "vectorCapability");
    if (implementation instanceof ScalarDefinition definition) {
      definition.requireSignature(name, parameterTypes, returnType);
    }
    if (implementation instanceof AggregateDefinition definition) {
      definition.requireSignature(name, parameterTypes, returnType);
    }
  }

  /**
   * A plugin overload: null in, null out; evaluated row by row by {@code definition}; never fused.
   *
   * @throws IllegalArgumentException when the definition does not match the types
   */
  public static FunctionOverload plugin(
      String name,
      List<LogicalTypeId> parameterTypes,
      LogicalTypeId returnType,
      Determinism determinism,
      ScalarDefinition definition) {
    return new FunctionOverload(
        name,
        parameterTypes,
        returnType,
        false,
        NullRule.PROPAGATE,
        determinism,
        SideEffect.NONE,
        ErrorBehavior.RUNTIME,
        definition,
        VectorCapability.SCALAR_ONLY,
        CODEGEN_ABI_VERSION);
  }

  /**
   * A plugin aggregate overload over one argument, {@code DISTINCT} or not: nulls skipped, null
   * over no value; updated, combined and finished by {@code definition}; never fused.
   *
   * @throws IllegalArgumentException when the definition does not match the types
   */
  public static FunctionOverload pluginAggregate(
      String name,
      LogicalTypeId argumentType,
      LogicalTypeId returnType,
      boolean distinct,
      AggregateDefinition definition) {
    return new FunctionOverload(
        name,
        List.of(argumentType),
        returnType,
        distinct,
        NullRule.IGNORE_NULLS,
        Determinism.DETERMINISTIC,
        SideEffect.NONE,
        ErrorBehavior.RUNTIME,
        definition,
        VectorCapability.SCALAR_ONLY,
        CODEGEN_ABI_VERSION);
  }

  /** The built-in implementation, or {@link ScalarImplementation#PLUGIN} for a plugin overload. */
  public ScalarImplementation scalarImplementation() {
    return implementation instanceof ScalarImplementation builtIn
        ? builtIn
        : ScalarImplementation.PLUGIN;
  }

  /** Whether binding may use this overload; {@code false} for native-fidelity registrations. */
  public boolean isImplemented() {
    return implementation != ScalarImplementation.UNIMPLEMENTED;
  }

  /** Native {@code ScalarOrAggregateFunction::signatureToString}, e.g. {@code (STRING) -> DATE}. */
  public String signature() {
    return typeList(parameterTypes) + " -> " + returnType.name();
  }

  /** Native {@code LogicalTypeUtils::toString} of a type-ID list: {@code ()} when empty. */
  public static String typeList(List<LogicalTypeId> types) {
    StringBuilder out = new StringBuilder("(");
    for (int i = 0; i < types.size(); i++) {
      out.append(i == 0 ? "" : ",").append(types.get(i).name());
    }
    return out.append(')').toString();
  }
}
