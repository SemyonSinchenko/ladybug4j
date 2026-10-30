package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The immutable, binder-free description of one expression tree node, one variant per native
 * evaluator family: a {@link Literal}, a {@link Reference} to an input vector, a scalar {@link
 * Function} with its kernel descriptor, or an {@link Unsupported} placeholder family. Each worker
 * creates its own evaluators from a shared description through {@link ExpressionEvaluators#create}.
 *
 * <p>Descriptions compare structurally and cache their hash code, so plan-time code can key on them
 * without re-walking the tree.
 *
 * <p>Lifetime: immutable plan data ({@code IMMUTABLE_PLAN}); safe to share between workers.
 */
public sealed interface ExpressionDescription {

  /** The native evaluator family of this node. */
  EvaluatorFamily family();

  /** The logical result type; {@link LogicalTypeId#ANY} for a placeholder family. */
  LogicalTypeId type();

  /** The source span and rendering of the expression. */
  SourceRef source();

  /**
   * A constant: a {@code Boolean} ({@code BOOL}), {@code Long} ({@code INT64}), {@link Int128}
   * ({@code INT128}), {@code Integer} day count ({@code DATE}), {@link Utf8Constant} ({@code
   * STRING}), or {@code null} of any of those types or of {@code ANY}.
   */
  final class Literal implements ExpressionDescription {
    private final LogicalTypeId type;
    private final Object value;
    private final SourceRef source;
    private final int hash;

    public Literal(LogicalTypeId type, Object value, SourceRef source) {
      this.type = Objects.requireNonNull(type, "type");
      this.source = Objects.requireNonNull(source, "source");
      boolean typed =
          switch (type) {
            case BOOL -> value == null || value instanceof Boolean;
            case INT64 -> value == null || value instanceof Long;
            case INT128 -> value == null || value instanceof Int128;
            case DATE -> value == null || value instanceof Integer;
            case STRING -> value == null || value instanceof Utf8Constant;
            case ANY -> value == null;
            case NODE,
                REL,
                RECURSIVE_REL,
                SERIAL,
                INT32,
                INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                DOUBLE,
                FLOAT,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                DECIMAL,
                INTERNAL_ID,
                UINT128,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                false;
          };
      if (!typed) {
        throw new IllegalArgumentException(
            "literal of type " + type + " cannot hold " + describe(value));
      }
      this.value = value;
      this.hash = Objects.hash(type, valueHash(value), source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.LITERAL;
    }

    @Override
    public LogicalTypeId type() {
      return type;
    }

    /** The constant, or {@code null}. */
    public Object value() {
      return value;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Literal that
          && hash == that.hash
          && type == that.type
          && valueEquals(value, that.value)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Literal[" + type + " " + source.renderedText() + "]";
    }

    private static String describe(Object value) {
      return value == null ? "null" : value.getClass().getSimpleName();
    }

    private static int valueHash(Object value) {
      return value instanceof Utf8Constant text
          ? Arrays.hashCode(text.copyBytes())
          : Objects.hashCode(value);
    }

    private static boolean valueEquals(Object left, Object right) {
      if (left instanceof Utf8Constant l && right instanceof Utf8Constant r) {
        return Arrays.equals(l.copyBytes(), r.copyBytes());
      }
      return Objects.equals(left, right);
    }
  }

  /** A read of an input vector already computed into the caller's chunks. */
  final class Reference implements ExpressionDescription {
    private final LogicalTypeId type;
    private final DataPos position;
    private final SourceRef source;
    private final int hash;

    public Reference(LogicalTypeId type, DataPos position, SourceRef source) {
      this.type = Objects.requireNonNull(type, "type");
      this.position = Objects.requireNonNull(position, "position");
      this.source = Objects.requireNonNull(source, "source");
      this.hash = Objects.hash(type, position, source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.REFERENCE;
    }

    @Override
    public LogicalTypeId type() {
      return type;
    }

    /** The input vector's position. */
    public DataPos position() {
      return position;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Reference that
          && hash == that.hash
          && type == that.type
          && position.equals(that.position)
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Reference[" + type + " " + position + " " + source.renderedText() + "]";
    }
  }

  /** A scalar function over its children, evaluated by the kernel its descriptor names. */
  final class Function implements ExpressionDescription {
    private final FunctionOverload overload;
    private final KernelDescriptor kernel;
    private final List<ExpressionDescription> children;
    private final LogicalTypeId type;
    private final SourceRef source;
    private final int hash;

    public Function(
        FunctionOverload overload,
        KernelDescriptor kernel,
        List<ExpressionDescription> children,
        LogicalTypeId type,
        SourceRef source) {
      this.overload = Objects.requireNonNull(overload, "overload");
      this.kernel = Objects.requireNonNull(kernel, "kernel");
      this.children = List.copyOf(children);
      this.type = Objects.requireNonNull(type, "type");
      this.source = Objects.requireNonNull(source, "source");
      if (kernel.implementation() != overload.scalarImplementation()) {
        throw new IllegalArgumentException(
            "kernel " + kernel.implementation() + " does not implement " + overload.name());
      }
      if (kernel.inputTypes().size() != this.children.size()) {
        throw new IllegalArgumentException(
            overload.name()
                + " kernel takes "
                + kernel.inputTypes().size()
                + " inputs, got "
                + this.children.size());
      }
      this.hash = Objects.hash(overload, kernel, this.children, type, source);
    }

    @Override
    public EvaluatorFamily family() {
      return EvaluatorFamily.FUNCTION;
    }

    @Override
    public LogicalTypeId type() {
      return type;
    }

    /** The resolved overload. */
    public FunctionOverload overload() {
      return overload;
    }

    /** The kernel descriptor of the overload's physical input types. */
    public KernelDescriptor kernel() {
      return kernel;
    }

    /** The argument descriptions in native order. */
    public List<ExpressionDescription> children() {
      return children;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Function that
          && hash == that.hash
          && overload.equals(that.overload)
          && kernel.equals(that.kernel)
          && children.equals(that.children)
          && type == that.type
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Function[" + overload.name() + " " + source.renderedText() + "]";
    }
  }

  /**
   * A native evaluator family without a Ladybug4j implementation. Creating an evaluator from it
   * fails with {@code LBJ-expression-<family>} before any buffer is allocated.
   */
  final class Unsupported implements ExpressionDescription {
    private final EvaluatorFamily family;
    private final SourceRef source;
    private final int hash;

    public Unsupported(EvaluatorFamily family, SourceRef source) {
      this.family = Objects.requireNonNull(family, "family");
      this.source = Objects.requireNonNull(source, "source");
      if (family == EvaluatorFamily.LITERAL
          || family == EvaluatorFamily.REFERENCE
          || family == EvaluatorFamily.FUNCTION) {
        throw new IllegalArgumentException(family + " is an implemented family");
      }
      this.hash = Objects.hash(family, source);
    }

    @Override
    public EvaluatorFamily family() {
      return family;
    }

    @Override
    public LogicalTypeId type() {
      return LogicalTypeId.ANY;
    }

    @Override
    public SourceRef source() {
      return source;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Unsupported that
          && family == that.family
          && source.equals(that.source);
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public String toString() {
      return "Unsupported[" + family + " " + source.renderedText() + "]";
    }
  }
}
