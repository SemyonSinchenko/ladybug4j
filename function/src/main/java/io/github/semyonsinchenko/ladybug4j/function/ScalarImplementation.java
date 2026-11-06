package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Identity of the per-value implementation in {@code function.scalar} an overload evaluates with.
 * Stable codes are explicit Java-side identities, never ordinals.
 */
public enum ScalarImplementation implements StableCode {
  /** Registered only so resolution and diagnostics match native; binding to it is unsupported. */
  UNIMPLEMENTED(0),

  EQUALS(10),
  NOT_EQUALS(11),
  LESS_THAN(12),
  LESS_THAN_EQUALS(13),
  GREATER_THAN(14),
  GREATER_THAN_EQUALS(15),
  /** Three-valued conjunction. */
  AND(20),

  IS_NOT_NULL(30),
  /** Byte-string containment through {@code StringKernels}. */
  CONTAINS(40),

  /** {@code DateParser} string-to-date conversion. */
  TO_DATE(50),

  // Aggregates: accumulated by the aggregate operators, no per-value function. COUNT covers
  // COUNT_STAR, which has no parameter.
  COUNT(60),
  SUM(61),
  AVG(62),
  MIN(63),
  MAX(64),

  // List and array functions (change 109), over complete LIST/ARRAY operand types.
  /** {@code LIST_CREATION}: a list of its arguments, null elements kept. */
  LIST_CREATION(70),
  /** {@code ARRAY_VALUE}: a fixed-size array of its arguments. */
  ARRAY_VALUE(71),
  /** {@code SIZE} and {@code CARDINALITY} of a list or array. */
  LIST_SIZE(72),
  /** {@code LIST_EXTRACT}: the 1-based element; a negative index counts from the end. */
  LIST_EXTRACT(73),
  /** {@code LIST_SLICE}: the inclusive, normalized 1-based range as a list. */
  LIST_SLICE(74),
  /** {@code LIST_CONTAINS} and {@code IN}: whether a non-null element equals the value. */
  LIST_CONTAINS(75),
  /** {@code LIST_POSITION}: the 1-based position of the first equal element, zero if none. */
  LIST_POSITION(76),
  LIST_CONCAT(77),
  LIST_APPEND(78),
  LIST_PREPEND(79),
  LIST_REVERSE(80),
  /** {@code RANGE} over {@code INT64}: inclusive end, default step 1. */
  RANGE(81),
  /** {@code LIST_TRANSFORM}: the lambda body evaluated per element. */
  LIST_TRANSFORM(82),
  /** {@code LIST_FILTER}: the elements whose lambda body is a valid {@code true}. */
  LIST_FILTER(83),

  // Struct, map and union functions (change 112), over complete STRUCT/MAP/UNION operand types.
  /** {@code STRUCT_PACK} and struct literals: a valid struct of its arguments, nulls kept. */
  STRUCT_PACK(90),
  /** {@code STRUCT_EXTRACT} and field access: the field named by the bound literal key. */
  STRUCT_EXTRACT(91),
  /** {@code MAP}: the entries of equal-length key and value lists, in order. */
  MAP_CREATION(92),
  /** {@code MAP_EXTRACT} and {@code ELEMENT_AT}: the values of every entry whose key equals. */
  MAP_EXTRACT(93),
  MAP_KEYS(94),
  MAP_VALUES(95),
  /** {@code UNION_VALUE}: a valid one-member union, even over a null argument. */
  UNION_VALUE(96),
  /** {@code UNION_TAG}: the active member's name. */
  UNION_TAG(97),
  /** {@code UNION_EXTRACT}: the named member's value when it is active, else null. */
  UNION_EXTRACT(98),

  /**
   * The internal {@code LABEL} rewrite: the label at the internal ID's table position of a
   * table-indexed {@code STRING} list. Registered as an internal descriptor only.
   */
  LABEL(101),

  /**
   * The node/rel pattern evaluator's assembly: a {@code NODE} or {@code REL} value of its field
   * operands, null exactly where its {@code _ID} operand is null. Registered as an internal
   * descriptor only.
   */
  PATTERN_PACK(102);

  private final int stableCode;

  ScalarImplementation(int stableCode) {
    this.stableCode = stableCode;
  }

  /** Whether this is an aggregate's implementation, accumulated by the aggregate operators. */
  public boolean isAggregate() {
    return switch (this) {
      case COUNT, SUM, AVG, MIN, MAX -> true;
      case UNIMPLEMENTED,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK ->
          false;
    };
  }

  /** Whether this is a list or array function of change 109. */
  public boolean isList() {
    return switch (this) {
      case LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER ->
          true;
      case UNIMPLEMENTED,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK ->
          false;
    };
  }

  /** Whether this is a struct, map or union function of change 112. */
  public boolean isNested() {
    return switch (this) {
      case LABEL,
          PATTERN_PACK,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT ->
          true;
      case UNIMPLEMENTED,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER ->
          false;
    };
  }

  /** Whether the function takes any number of arguments, as native {@code isVarLength}. */
  public boolean isVarLength() {
    return this == LIST_CREATION
        || this == ARRAY_VALUE
        || this == STRUCT_PACK
        || this == PATTERN_PACK;
  }

  /** Whether the function's second argument is a lambda, as native {@code isListLambda}. */
  public boolean isListLambda() {
    return this == LIST_TRANSFORM || this == LIST_FILTER;
  }

  @Override
  public int stableCode() {
    return stableCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
