package io.github.semyonsinchenko.ladybug4j.function;

import java.util.Objects;

/**
 * The per-value definition method of a scalar kernel: the owner class's simple name and the method
 * name, for example {@code ("ComparisonDefinitions", "lessThanInt64")}.
 *
 * <p>This record is also the type of {@link KernelDescriptor#definition()} in every downstream
 * reference this descriptor's definition is read from. The {@link #NONE} constant marks a
 * descriptor with no per-value definition, such as an aggregate input; it is never fusable.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public record KernelMethod(String owner, String method) {

  /** The descriptor has no per-value definition. */
  public static final KernelMethod NONE = new KernelMethod("", "");

  public KernelMethod {
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(method, "method");
    if (owner.isEmpty() != method.isEmpty()) {
      throw new IllegalArgumentException("owner and method must both be set or both be empty");
    }
  }

  /** Whether this names no definition. */
  public boolean isNone() {
    return owner.isEmpty();
  }

  /** The fully qualified reference of the definition method. */
  public String reference() {
    if (isNone()) {
      throw new IllegalStateException("KernelMethod.NONE has no reference");
    }
    return owner + "." + method;
  }
}
