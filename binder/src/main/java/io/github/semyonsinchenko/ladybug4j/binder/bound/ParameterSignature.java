package io.github.semyonsinchenko.ladybug4j.binder.bound;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.List;

/**
 * The parameter names of a statement in source order of first occurrence, and the supplied type of
 * each ({@code ANY} for an untyped null). Two executions with equal signatures bind to equal
 * statements unless the statement is value dependent, as native {@code canReuseCachedPlanWith}
 * compares parameter types.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record ParameterSignature(List<String> names, List<LogicalType> types) {

  public static final ParameterSignature NONE = new ParameterSignature(List.of(), List.of());

  public ParameterSignature {
    names = List.copyOf(names);
    types = List.copyOf(types);
    if (names.size() != types.size()) {
      throw new IllegalArgumentException("a parameter signature needs one type per name");
    }
  }

  /** The signature of {@code names} under {@code values}; every name must have a value. */
  public static ParameterSignature of(List<String> names, ParameterValues values) {
    return names.isEmpty() ? NONE : new ParameterSignature(names, values.signature(names));
  }
}
