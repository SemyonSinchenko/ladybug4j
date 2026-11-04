package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.util.List;
import java.util.Objects;

/**
 * One resolved overload of a function descriptor, mirroring a native {@code ScalarFunction} or
 * {@code AggregateFunction} entry of a function set: the native function name (an alias such as
 * {@code DATE} resolves to overloads named {@code TO_DATE}), parameter and return types, the
 * aggregate {@code DISTINCT} flag, and the semantic facts later stages need for legality, folding,
 * scalar evaluation, and code generation.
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
    ScalarImplementation scalarImplementation,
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
    Objects.requireNonNull(scalarImplementation, "scalarImplementation");
    Objects.requireNonNull(vectorCapability, "vectorCapability");
  }

  /** Whether binding may use this overload; {@code false} for native-fidelity registrations. */
  public boolean isImplemented() {
    return scalarImplementation != ScalarImplementation.UNIMPLEMENTED;
  }

  /** Native {@code ScalarOrAggregateFunction::signatureToString}, e.g. {@code (STRING) -> DATE}. */
  public String signature() {
    return typeList(parameterTypes) + " -> " + returnType.name();
  }

  /** Native {@code LogicalTypeUtils::toString} of a type-ID list: {@code ()} when empty. */
  static String typeList(List<LogicalTypeId> types) {
    StringBuilder out = new StringBuilder("(");
    for (int i = 0; i < types.size(); i++) {
      out.append(i == 0 ? "" : ",").append(types.get(i).name());
    }
    return out.append(')').toString();
  }
}
