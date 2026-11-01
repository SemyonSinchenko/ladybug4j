package io.github.semyonsinchenko.ladybug4j.catalog;

import java.util.List;

/**
 * One decoded native parsed-expression frame: the unevaluated default-expression grammar embedded
 * in every property definition. The frame keeps the native shape - expression type byte, alias, raw
 * name, recursive children, then the per-type payload - as pure metadata. Nothing evaluates an
 * expression or claims query semantics; the binder and scalar engine consume these frames in later
 * stages.
 *
 * <p>Version 49 serializes exactly the literal, variable, property, function, and case variants.
 * The parameter and subquery variants are unreachable on disk (native serialization raises for
 * them), and every other expression type is unreachable in the native deserializer; the reader
 * rejects all of them deterministically.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record ParsedExpression(
    int expressionType,
    String alias,
    String rawName,
    List<ParsedExpression> children,
    Payload payload) {

  /** The per-type payload of one expression frame. */
  public sealed interface Payload {
    /** A typed literal value frame. */
    record Literal(LiteralValue value) implements Payload {}

    /** A variable reference. */
    record Variable(String variableName) implements Payload {}

    /** A property reference. */
    record Property(String propertyName) implements Payload {}

    /** A function call with its distinct flag and optional-argument names. */
    record Function(boolean isDistinct, String functionName, List<String> optionalArguments)
        implements Payload {
      public Function {
        optionalArguments = List.copyOf(optionalArguments);
      }
    }

    /** One WHEN/THEN arm of a case expression. */
    record Alternative(ParsedExpression whenExpression, ParsedExpression thenExpression) {}

    /** A case expression with optional operand and optional else expression. */
    record Case(
        ParsedExpression operand, List<Alternative> alternatives, ParsedExpression elseExpression)
        implements Payload {
      public Case {
        alternatives = List.copyOf(alternatives);
      }
    }
  }

  /**
   * One typed literal value frame: the logical type identity, the native null flag, the child
   * count, and the typed payload. The payload is {@link Boolean}, {@link Long}, {@link Double},
   * {@link String}, an opaque-width marker, or {@code null} when the value is null or its physical
   * type carries no payload (native {@code ANY}). Nested frames never occur: the type-frame decoder
   * rejects list/array/struct physicals before a literal can carry them.
   *
   * <p>The native serializer writes the payload unconditionally, including for null values, so
   * {@code value} is null exactly when {@code isNull} is set while the frame still consumed its
   * bytes. Only the plain {@code CREATE} shape ({@code LITERAL NULL}) and the benchmark scalar
   * types are expected in fixtures; other valid fixed-width value frames decode as bounded opaque
   * metadata, and native-unreachable payloads (pointer) or unconfirmable widths fail
   * deterministically.
   */
  public record LiteralValue(
      LogicalTypeFrame type, boolean isNull, int childrenSize, Object value) {

    /** Whether this literal is the plain {@code NULL} default of a normal {@code CREATE}. */
    public boolean isPlainNull() {
      return isNull && value == null;
    }
  }

  public ParsedExpression {
    children = List.copyOf(children);
  }

  /** The number of direct child expressions. */
  public int childCount() {
    return children.size();
  }

  /** Compact stable rendering used by reports: the raw name when present, else the type byte. */
  @Override
  public String toString() {
    if (rawName != null && !rawName.isEmpty()) {
      return rawName;
    }
    return "expression<" + expressionType + ">";
  }
}
