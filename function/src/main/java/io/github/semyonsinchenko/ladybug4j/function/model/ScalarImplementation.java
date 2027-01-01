package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Identity of the per-value implementation in {@code function.scalar} an overload evaluates with.
 * Stable codes are explicit Java-side identities, never ordinals.
 */
public enum ScalarImplementation implements StableCode, FunctionImplementation {
  /** Registered only so resolution and diagnostics match native; binding to it is unsupported. */
  UNIMPLEMENTED(0),

  /**
   * A plugin function's overload, evaluated by its {@link
   * io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition}; never fused.
   */
  PLUGIN(1),

  EQUALS(10),
  NOT_EQUALS(11),
  LESS_THAN(12),
  LESS_THAN_EQUALS(13),
  GREATER_THAN(14),
  GREATER_THAN_EQUALS(15),
  /** Three-valued conjunction. */
  AND(20),
  /** Three-valued negation: null for a null operand. */
  NOT(21),
  /** Three-valued disjunction: true dominates, null only when no argument is true. */
  OR(22),

  IS_NOT_NULL(30),
  IS_NULL(31),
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

  // List and array functions, over complete LIST/ARRAY operand types.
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

  // List quantifiers: list lambdas counting the elements whose predicate is a valid
  // true, mapped to BOOL by the quantifier's comparison with the list size.
  /** {@code ALL}: every element's predicate is true. */
  QUANTIFIER_ALL(84),
  /** {@code ANY}: at least one element's predicate is true. */
  QUANTIFIER_ANY(85),
  /** {@code NONE}: no element's predicate is true. */
  QUANTIFIER_NONE(86),
  /** {@code SINGLE}: exactly one element's predicate is true. */
  QUANTIFIER_SINGLE(87),

  // Struct, map and union functions, over complete STRUCT/MAP/UNION operand types.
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
  PATTERN_PACK(102),

  // Path values.
  /**
   * The path evaluator's assembly: a {@code RECURSIVE_REL} of its segments' node values,
   * relationship values and recursive relationship values. Registered as an internal descriptor
   * only.
   */
  PATH_PACK(103),
  /** {@code NODES}: the path's {@code _NODES} list (native struct extract of field 0). */
  PATH_NODES(104),
  /** {@code RELS} and {@code RELATIONSHIPS}: the path's {@code _RELS} list (field 1). */
  PATH_RELS(105),
  /** {@code IS_TRAIL}: no relationship {@code _ID} repeats in the path. */
  IS_TRAIL(106),
  /** {@code IS_ACYCLIC}: no node {@code _ID} repeats in the path. */
  IS_ACYCLIC(107),
  /** {@code PROPERTIES(list, key)}: the named field of every element of a graph list. */
  PROPERTIES(108),

  // Checked INT64 arithmetic; every other arithmetic overload is UNIMPLEMENTED.
  ADD(110),
  SUBTRACT(111),
  MULTIPLY(112),
  /** Truncating division; a zero divisor and {@code INT64} minimum over {@code -1} fail. */
  DIVIDE(113),
  /** Remainder with the dividend's sign; fails as {@link #DIVIDE} does. */
  MODULO(114),
  NEGATE(115),

  // Integer casts, one per physical target width; a SERIAL target is the INT64 cast.
  // A narrowing cast fails on a value outside the target range.
  CAST_TO_INT64(116),
  CAST_TO_INT32(117),
  CAST_TO_INT16(118),
  CAST_TO_INT8(119),
  CAST_TO_UINT64(120),
  CAST_TO_UINT32(121),
  CAST_TO_UINT16(122),
  CAST_TO_UINT8(123),

  // Floating types: ^ over DOUBLE (C pow), and the casts to the floating types.
  POWER(124),
  CAST_TO_DOUBLE(125),
  CAST_TO_FLOAT(126),

  CAST_TO_INT128(127),
  CAST_TO_UINT128(128),
  /** {@code CAST(<string> AS BOOL)} and {@code TO_BOOL}: native's {@code castStringToBool}. */
  CAST_TO_BOOL(281),
  /** {@code CAST(x AS DECIMAL(p, s))}; over a decimal the mapper refines it to a rescale. */
  CAST_TO_DECIMAL(129),

  /**
   * Kernel refinements the expression mapper chooses for decimal operands from their bound types;
   * no registry overload names them. Each decimal kernel takes the result's precision bound and
   * rescaling factor as constants.
   */
  DECIMAL_ADD(130),
  DECIMAL_SUBTRACT(131),
  /** Decimal {@code *}, whose operands keep their types; the result width varies. */
  DECIMAL_MULTIPLY(132),
  /** A cast between decimals to a scale at least the source's. */
  DECIMAL_UPSCALE(133),
  /** A cast between decimals to a smaller scale, rounding half away from zero. */
  DECIMAL_DOWNSCALE(134),
  /** A cast from a decimal to an integer, 128-bit or floating type. */
  CAST_FROM_DECIMAL(135),
  /**
   * The comparisons of two {@code INT128}-backed exact values at different scales (a decimal with a
   * decimal or an {@code INT128}), exact over the scaled integers where native compares {@code
   * DOUBLE} casts. Each takes both operands' rescaling factors as constants.
   */
  DECIMAL_EQUALS(142),
  DECIMAL_NOT_EQUALS(143),
  DECIMAL_LESS_THAN(144),
  DECIMAL_LESS_THAN_EQUALS(145),
  DECIMAL_GREATER_THAN(146),
  DECIMAL_GREATER_THAN_EQUALS(147),
  /**
   * Decimal {@code *} whose result precision is capped at 38 below {@code p1 + p2 + 1} (an integer
   * operand's {@code DECIMAL(d, 0)}): checked against the result bound.
   */
  DECIMAL_MULTIPLY_CAPPED(148),
  /**
   * Decimal {@code /}: the quotient of operands widened to {@code DECIMAL(38, s)} at Spark's
   * quotient scale, rounded half away from zero and checked against the result bound.
   */
  DECIMAL_DIVIDE(293),
  /**
   * Decimal {@code %} whose operands do not both have the result type: the remainder of operands
   * widened to {@code DECIMAL(38, s1)} and {@code DECIMAL(38, s2)} at the larger scale, truncated
   * with the dividend's sign; bounded by construction, so only a zero divisor fails.
   */
  DECIMAL_MODULO(294),

  // Temporal casts, one per target among DATE and the timestamp types. The kernel is
  // chosen by the source and target logical types, since every timestamp is physical INT64.
  CAST_TO_DATE(136),
  CAST_TO_TIMESTAMP(137),
  CAST_TO_TIMESTAMP_SEC(138),
  CAST_TO_TIMESTAMP_MS(139),
  CAST_TO_TIMESTAMP_NS(140),
  CAST_TO_TIMESTAMP_TZ(141),

  /**
   * {@code DATE - DATE} and {@code TIMESTAMP - TIMESTAMP}. They have their own implementations
   * because their physical inputs equal those of integer {@code SUBTRACT}, whose kernels have
   * another output type.
   */
  DATE_DIFF(149),
  TIMESTAMP_DIFF(150),

  // The temporal functions. A unit is a bound INT32 constant, the first argument.
  /** A calendar or time part of a {@code DATE} or {@code TIMESTAMP}. */
  TEMPORAL_PART(160),
  /** {@code date_part('SECOND', x)}: seconds with their fraction, as {@code DECIMAL(8,6)}. */
  TEMPORAL_SECOND_PART(161),
  INTERVAL_PART(162),
  INTERVAL_SECOND_PART(163),
  /** {@code date_trunc} of a {@code DATE} or {@code TIMESTAMP}, keeping the input type. */
  TEMPORAL_TRUNC(164),
  LAST_DAY(165),
  MAKE_DATE(166),
  /** An {@code INT64} count of a bound epoch unit to a microsecond instant. */
  FROM_EPOCH(167),
  /** A microsecond instant to a floored {@code INT64} count of a bound epoch unit. */
  TO_EPOCH(168),
  UNIX_DATE(169),
  DATE_FROM_UNIX_DATE(170),
  /** An {@code INTERVAL} of an {@code INT64} count of a bound unit, checked. */
  INTERVAL_OF(171),
  /** The epoch-anchored bucket of a constant positive {@code INTERVAL} width. */
  TIME_BUCKET(172),
  /** A {@code TIMESTAMP_TZ} instant to wall-clock time in a bound zone handle. */
  INSTANT_TO_LOCAL(173),
  /** A wall-clock value to its instant in a bound zone handle. */
  LOCAL_TO_INSTANT(174),
  /** {@code TIMESTAMP_TZ + INTERVAL} in a bound zone other than UTC. */
  INSTANT_ADD_INTERVAL(175),
  /** {@code TIMESTAMP_TZ - INTERVAL} in a bound zone other than UTC. */
  INSTANT_SUBTRACT_INTERVAL(176),
  /** {@code date_trunc} of a {@code TIMESTAMP_TZ} in a bound zone. */
  INSTANT_TRUNC(177),
  /** Whether a {@code DOUBLE} is NaN or infinite: Spark's epoch seconds give NULL for these. */
  IS_NOT_FINITE(178),
  /** Fractional {@code DOUBLE} epoch seconds to a microsecond instant. */
  FROM_EPOCH_SECONDS(179),
  // Computed strings and pattern parsing run interpreted.
  DAY_NAME(180),
  MONTH_NAME(181),
  INTERVAL_TO_TEXT(182),
  TEXT_TO_INTERVAL(183),
  /** {@code date_format} of a wall-clock value. */
  FORMAT_LOCAL(184),
  /** {@code date_format} of a {@code TIMESTAMP_TZ} instant. */
  FORMAT_INSTANT(185),
  PARSE_DATE_PATTERN(186),
  PARSE_INSTANT_PATTERN(187),
  /** Spark's cast of text to {@code DATE}. */
  PARSE_DATE_DEFAULT(188),
  /** Spark's cast of text to an instant in a bound zone. */
  PARSE_INSTANT_DEFAULT(189),
  /** A run-time cast of text to {@code TIMESTAMP}, by the parser constants fold with. */
  PARSE_TIMESTAMP_TEXT(190),
  /** {@code STARTS_WITH} and {@code PREFIX}: a byte prefix. */
  STARTS_WITH(191),
  /** {@code ENDS_WITH} and {@code SUFFIX}: a byte suffix. */
  ENDS_WITH(192),
  /** {@code LOWER}, {@code TOLOWER} and {@code LCASE}: simple case mapping per code point. */
  LOWER(193),
  /** {@code UPPER}, {@code TOUPPER} and {@code UCASE}. */
  UPPER(194),
  /** {@code INITCAP}: lower-cased, the first code point upper-cased. */
  INITCAP(195),
  /** {@code TRIM}: ASCII whitespace removed on both sides. */
  TRIM(196),
  /** {@code LTRIM}. */
  LTRIM(197),
  /** {@code RTRIM}. */
  RTRIM(198),
  /** {@code REPEAT}: the string a number of times. */
  REPEAT(199),
  /** {@code REPLACE}: every occurrence of a non-empty search string. */
  REPLACE(200),
  /** {@code LPAD}: cut or padded on the left to a width in code points. */
  LPAD(201),
  /** {@code RPAD}. */
  RPAD(202),
  /** {@code SUBSTRING} and {@code SUBSTR}: by grapheme cluster. */
  SUBSTRING(203),
  /** {@code LEFT}. */
  LEFT(204),
  /** {@code RIGHT}. */
  RIGHT(205),
  /** {@code REVERSE} over {@code STRING}. */
  REVERSE(206),
  /** {@code ARRAY_EXTRACT} over {@code STRING}: one grapheme cluster. */
  STRING_EXTRACT(207),
  /** {@code LIST_EXTRACT} and {@code LIST_ELEMENT} over {@code STRING}. */
  STRING_LIST_EXTRACT(208),
  /** {@code SIZE} over {@code STRING}: the grapheme cluster count. */
  STRING_SIZE(209),
  /** {@code SPLIT_PART}. */
  SPLIT_PART(210),
  /** {@code CAST(BLOB AS STRING)}: native's {@code Blob::toString}. */
  BLOB_TO_TEXT(211),
  /** {@code BLOB}, {@code TO_BLOB} and {@code CAST(STRING AS BLOB)}. */
  TEXT_TO_BLOB(212),
  /** {@code CAST(UUID AS STRING)}. */
  UUID_TO_TEXT(213),
  /** {@code UUID}, {@code TO_UUID} and {@code CAST(STRING AS UUID)}. */
  TEXT_TO_UUID(214),
  /** The bytes unchanged: casts between {@code STRING} and {@code JSON}, and {@code ENCODE}. */
  COPY_TEXT(215),
  /** {@code OCTET_LENGTH}. */
  OCTET_LENGTH(216),
  /** {@code DECODE}. */
  DECODE(217),
  /** {@code REGEXP_FULL_MATCH} and the {@code =~} operator. */
  REGEXP_FULL_MATCH(218),
  /** {@code REGEXP_MATCHES}. */
  REGEXP_MATCHES(219),
  /**
   * {@code REGEXP_REPLACE} with a {@code STRING} literal pattern, whose backslash pairs collapse.
   */
  REGEXP_REPLACE(220),
  /** {@code REGEXP_EXTRACT}. */
  REGEXP_EXTRACT(222),
  /** {@code REGEXP_EXTRACT_ALL}. */
  REGEXP_EXTRACT_ALL(223),
  /** {@code REGEXP_SPLIT_TO_ARRAY}. */
  REGEXP_SPLIT_TO_ARRAY(224),
  /** {@code CONCAT}: any number of strings, nulls skipped. */
  CONCAT(225),
  /** {@code CONCAT_WS}: a separator and any number of strings, nulls skipped. */
  CONCAT_WS(226),
  /** {@code STRING_SPLIT}, {@code STR_SPLIT} and {@code STRING_TO_ARRAY}. */
  STRING_SPLIT(227),
  /** {@code LEVENSHTEIN}: the byte-wise edit distance. */
  LEVENSHTEIN(228),

  // Numeric functions: per-value definitions in ArithmeticDefinitions and
  // MathDefinitions. Floating ones use StrictMath (fdlibm), so every path agrees bit for bit.
  /** {@code ABS} over integer and floating types; signed minimum overflows. */
  ABS(229),
  /** {@code FLOOR}: the identity over integers. */
  FLOOR(230),
  /** {@code CEIL} and {@code CEILING}: the identity over integers. */
  CEIL(231),
  /** {@code FLOOR} of {@code DECIMAL(p, s)}: {@code DECIMAL(p, 0)}, the exact floor. */
  DECIMAL_FLOOR(291),
  /** {@code CEIL} of {@code DECIMAL(p, s)}: {@code DECIMAL(p, 0)}, the exact ceiling. */
  DECIMAL_CEIL(292),
  /** {@code ROUND(DOUBLE, INT64)}: half away from zero at a power-of-ten scale. */
  ROUND(232),
  /** {@code SIGN} to {@code INT64}. */
  SIGN(233),
  SQRT(234),
  CBRT(235),
  /** {@code LN}: the natural logarithm. */
  LN(236),
  /** {@code LOG} and {@code LOG10}. */
  LOG10(237),
  LOG2(238),
  SIN(239),
  COS(240),
  TAN(241),
  COT(242),
  ASIN(243),
  ACOS(244),
  ATAN(245),
  ATAN2(246),
  DEGREES(247),
  RADIANS(248),
  /** {@code EVEN}: rounds away from zero to the next even integer. */
  EVEN(249),
  /** {@code GAMMA(DOUBLE)}: glibc's {@code tgamma} values, through {@code GammaMath}. */
  GAMMA(289),
  /** {@code LGAMMA(DOUBLE)}: {@code log|Gamma(x)|}, glibc's {@code lgamma} values. */
  LGAMMA(290),
  /** {@code FACTORIAL(INT64)}: checked, unlike native's wrapping product. */
  FACTORIAL(252),
  /** {@code PI()}: folded at bind time. */
  PI(253),
  /** {@code BITWISE_AND} and {@code &}. */
  BITWISE_AND(254),
  /** {@code BITWISE_OR} and {@code |}. */
  BITWISE_OR(255),
  BITWISE_XOR(256),
  /** {@code BITSHIFT_LEFT} and {@code <<}: the shift distance taken modulo 64. */
  BITSHIFT_LEFT(257),
  /** {@code BITSHIFT_RIGHT} and {@code >>}: arithmetic, distance modulo 64. */
  BITSHIFT_RIGHT(258),
  /** Three-valued exclusive disjunction: null for a null operand. */
  XOR(259),

  // List functions over the elements of one list: ordering, deduplication and reductions.
  /** {@code LIST_SORT}: the elements in ascending or descending order, nulls first or last. */
  LIST_SORT(260),
  /** {@code LIST_REVERSE_SORT}: the elements in descending order, nulls first or last. */
  LIST_REVERSE_SORT(261),
  /** {@code LIST_DISTINCT}: the first occurrence of each distinct non-null element. */
  LIST_DISTINCT(262),
  /** {@code LIST_UNIQUE}: the number of distinct non-null elements. */
  LIST_UNIQUE(263),
  /** {@code LIST_ANY_VALUE}: the first non-null element. */
  LIST_ANY_VALUE(264),
  /** {@code LIST_HAS_ALL}: whether every non-null element of the second list is in the first. */
  LIST_HAS_ALL(265),
  /** {@code LIST_HAS_ANY}: whether a non-null element of the second list is in the first. */
  LIST_HAS_ANY(266),
  /** {@code LIST_MIN}: the least non-null element. */
  LIST_MIN(267),
  /** {@code LIST_MAX}: the greatest non-null element. */
  LIST_MAX(268),
  /** {@code LIST_SUM}: the checked sum of the non-null elements, zero for none. */
  LIST_SUM(269),
  /** {@code LIST_PRODUCT}: the checked product of the non-null elements, one for none. */
  LIST_PRODUCT(270),
  /** {@code LIST_TO_STRING}: the non-null elements joined by a separator. */
  LIST_TO_STRING(271),
  /** {@code LIST_REDUCE}: the lambda folded over the elements from the first. */
  LIST_REDUCE(272),
  /** The {@code INT64} handle of a zone named by a {@code STRING} value; fails on no zone. */
  ZONE_HANDLE(273),
  MONTHS_BETWEEN(274),
  NEXT_DAY(275),
  MAKE_TIMESTAMP(276),
  /**
   * {@code CAST(x AS STRING)} of a {@code BOOL}, integer, 128-bit or floating value: native's
   * {@code TypeUtils::toString}.
   */
  CAST_TO_STRING(277),
  /** {@code CAST(x AS STRING)} of a decimal: its digits with the point {@code s} from the end. */
  DECIMAL_TO_TEXT(282),
  /** {@code CAST(x AS STRING)} of a {@code DATE}. */
  DATE_TO_TEXT(283),
  /** {@code CAST(x AS STRING)} of a {@code TIMESTAMP}. */
  TIMESTAMP_TO_TEXT(284),
  /** {@code CAST(x AS STRING)} of a {@code TIMESTAMP_TZ}: the UTC text with {@code +00}. */
  TIMESTAMP_TZ_TO_TEXT(285),
  /** {@code CAST(x AS STRING)} of a {@code TIMESTAMP_NS}: truncated to µs first. */
  TIMESTAMP_NS_TO_TEXT(286),
  /** {@code CAST(x AS STRING)} of a {@code TIMESTAMP_MS}. */
  TIMESTAMP_MS_TO_TEXT(287),
  /** {@code CAST(x AS STRING)} of a {@code TIMESTAMP_SEC}. */
  TIMESTAMP_SEC_TO_TEXT(288),
  COLLECT(278),
  /** {@code OFFSET(id)}: the offset half of an internal ID; {@code ROWID} rewrites to it. */
  OFFSET(279),
  /**
   * The one-argument {@code PROPERTIES(value)}: a {@code STRUCT} of its field operands, null
   * exactly where its first operand, which only decides nullness, is null. Registered as an
   * internal descriptor only; the binder builds its calls.
   */
  PROPERTIES_PACK(280);

  /** The six comparisons, in the order of {@link #SCALED_COMPARISONS}. */
  private static final ScalarImplementation[] COMPARISONS = {
    EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS
  };

  private static final ScalarImplementation[] SCALED_COMPARISONS = {
    DECIMAL_EQUALS,
    DECIMAL_NOT_EQUALS,
    DECIMAL_LESS_THAN,
    DECIMAL_LESS_THAN_EQUALS,
    DECIMAL_GREATER_THAN,
    DECIMAL_GREATER_THAN_EQUALS
  };

  private final int stableCode;

  ScalarImplementation(int stableCode) {
    this.stableCode = stableCode;
  }

  /** Whether this is an aggregate's implementation, accumulated by the aggregate operators. */
  public boolean isAggregate() {
    return switch (this) {
      case COUNT, SUM, AVG, MIN, MAX, COLLECT -> true;
      case UNIMPLEMENTED,
          PLUGIN,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
          ADD,
          SUBTRACT,
          MULTIPLY,
          DIVIDE,
          MODULO,
          NEGATE,
          CAST_TO_INT64,
          CAST_TO_INT32,
          CAST_TO_INT16,
          CAST_TO_INT8,
          CAST_TO_UINT64,
          CAST_TO_UINT32,
          CAST_TO_UINT16,
          CAST_TO_UINT8,
          POWER,
          ABS,
          FLOOR,
          CEIL,
          DECIMAL_FLOOR,
          DECIMAL_CEIL,
          ROUND,
          SIGN,
          SQRT,
          CBRT,
          LN,
          LOG10,
          LOG2,
          SIN,
          COS,
          TAN,
          COT,
          ASIN,
          ACOS,
          ATAN,
          ATAN2,
          DEGREES,
          RADIANS,
          EVEN,
          GAMMA,
          LGAMMA,
          FACTORIAL,
          PI,
          BITWISE_AND,
          BITWISE_OR,
          BITWISE_XOR,
          BITSHIFT_LEFT,
          BITSHIFT_RIGHT,
          XOR,
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
          CAST_TO_BOOL,
          DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DATE_DIFF,
          TIMESTAMP_DIFF,
          TEMPORAL_PART,
          TEMPORAL_SECOND_PART,
          INTERVAL_PART,
          INTERVAL_SECOND_PART,
          TEMPORAL_TRUNC,
          LAST_DAY,
          MAKE_DATE,
          ZONE_HANDLE,
          MONTHS_BETWEEN,
          NEXT_DAY,
          MAKE_TIMESTAMP,
          FROM_EPOCH,
          TO_EPOCH,
          UNIX_DATE,
          DATE_FROM_UNIX_DATE,
          INTERVAL_OF,
          TIME_BUCKET,
          INSTANT_TO_LOCAL,
          LOCAL_TO_INSTANT,
          INSTANT_ADD_INTERVAL,
          INSTANT_SUBTRACT_INTERVAL,
          INSTANT_TRUNC,
          IS_NOT_FINITE,
          FROM_EPOCH_SECONDS,
          DAY_NAME,
          MONTH_NAME,
          INTERVAL_TO_TEXT,
          TEXT_TO_INTERVAL,
          FORMAT_LOCAL,
          FORMAT_INSTANT,
          PARSE_DATE_PATTERN,
          PARSE_INSTANT_PATTERN,
          PARSE_DATE_DEFAULT,
          PARSE_INSTANT_DEFAULT,
          PARSE_TIMESTAMP_TEXT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DECIMAL,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ,
          CONTAINS,
          STARTS_WITH,
          ENDS_WITH,
          LOWER,
          UPPER,
          INITCAP,
          TRIM,
          LTRIM,
          RTRIM,
          REPEAT,
          REPLACE,
          LPAD,
          RPAD,
          SUBSTRING,
          LEFT,
          RIGHT,
          REVERSE,
          STRING_EXTRACT,
          STRING_LIST_EXTRACT,
          STRING_SIZE,
          SPLIT_PART,
          BLOB_TO_TEXT,
          TEXT_TO_BLOB,
          UUID_TO_TEXT,
          CAST_TO_STRING,
          DECIMAL_TO_TEXT,
          DATE_TO_TEXT,
          TIMESTAMP_TO_TEXT,
          TIMESTAMP_TZ_TO_TEXT,
          TIMESTAMP_NS_TO_TEXT,
          TIMESTAMP_MS_TO_TEXT,
          TIMESTAMP_SEC_TO_TEXT,
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_EXTRACT,
          REGEXP_EXTRACT_ALL,
          REGEXP_SPLIT_TO_ARRAY,
          CONCAT,
          CONCAT_WS,
          STRING_SPLIT,
          LEVENSHTEIN,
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
          LIST_SORT,
          LIST_REVERSE_SORT,
          LIST_DISTINCT,
          LIST_UNIQUE,
          LIST_ANY_VALUE,
          LIST_HAS_ALL,
          LIST_HAS_ANY,
          LIST_MIN,
          LIST_MAX,
          LIST_SUM,
          LIST_PRODUCT,
          LIST_TO_STRING,
          LIST_REDUCE,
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
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES,
          OFFSET,
          PROPERTIES_PACK ->
          false;
    };
  }

  /** Whether this is a list or array function, or a list quantifier. */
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
          LIST_SORT,
          LIST_REVERSE_SORT,
          LIST_DISTINCT,
          LIST_UNIQUE,
          LIST_ANY_VALUE,
          LIST_HAS_ALL,
          LIST_HAS_ANY,
          LIST_MIN,
          LIST_MAX,
          LIST_SUM,
          LIST_PRODUCT,
          LIST_TO_STRING,
          LIST_REDUCE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE ->
          true;
      case UNIMPLEMENTED,
          PLUGIN,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
          ADD,
          SUBTRACT,
          MULTIPLY,
          DIVIDE,
          MODULO,
          NEGATE,
          CAST_TO_INT64,
          CAST_TO_INT32,
          CAST_TO_INT16,
          CAST_TO_INT8,
          CAST_TO_UINT64,
          CAST_TO_UINT32,
          CAST_TO_UINT16,
          CAST_TO_UINT8,
          POWER,
          ABS,
          FLOOR,
          CEIL,
          DECIMAL_FLOOR,
          DECIMAL_CEIL,
          ROUND,
          SIGN,
          SQRT,
          CBRT,
          LN,
          LOG10,
          LOG2,
          SIN,
          COS,
          TAN,
          COT,
          ASIN,
          ACOS,
          ATAN,
          ATAN2,
          DEGREES,
          RADIANS,
          EVEN,
          GAMMA,
          LGAMMA,
          FACTORIAL,
          PI,
          BITWISE_AND,
          BITWISE_OR,
          BITWISE_XOR,
          BITSHIFT_LEFT,
          BITSHIFT_RIGHT,
          XOR,
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
          CAST_TO_BOOL,
          DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DATE_DIFF,
          TIMESTAMP_DIFF,
          TEMPORAL_PART,
          TEMPORAL_SECOND_PART,
          INTERVAL_PART,
          INTERVAL_SECOND_PART,
          TEMPORAL_TRUNC,
          LAST_DAY,
          MAKE_DATE,
          ZONE_HANDLE,
          MONTHS_BETWEEN,
          NEXT_DAY,
          MAKE_TIMESTAMP,
          FROM_EPOCH,
          TO_EPOCH,
          UNIX_DATE,
          DATE_FROM_UNIX_DATE,
          INTERVAL_OF,
          TIME_BUCKET,
          INSTANT_TO_LOCAL,
          LOCAL_TO_INSTANT,
          INSTANT_ADD_INTERVAL,
          INSTANT_SUBTRACT_INTERVAL,
          INSTANT_TRUNC,
          IS_NOT_FINITE,
          FROM_EPOCH_SECONDS,
          DAY_NAME,
          MONTH_NAME,
          INTERVAL_TO_TEXT,
          TEXT_TO_INTERVAL,
          FORMAT_LOCAL,
          FORMAT_INSTANT,
          PARSE_DATE_PATTERN,
          PARSE_INSTANT_PATTERN,
          PARSE_DATE_DEFAULT,
          PARSE_INSTANT_DEFAULT,
          PARSE_TIMESTAMP_TEXT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DECIMAL,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ,
          CONTAINS,
          STARTS_WITH,
          ENDS_WITH,
          LOWER,
          UPPER,
          INITCAP,
          TRIM,
          LTRIM,
          RTRIM,
          REPEAT,
          REPLACE,
          LPAD,
          RPAD,
          SUBSTRING,
          LEFT,
          RIGHT,
          REVERSE,
          STRING_EXTRACT,
          STRING_LIST_EXTRACT,
          STRING_SIZE,
          SPLIT_PART,
          BLOB_TO_TEXT,
          TEXT_TO_BLOB,
          UUID_TO_TEXT,
          CAST_TO_STRING,
          DECIMAL_TO_TEXT,
          DATE_TO_TEXT,
          TIMESTAMP_TO_TEXT,
          TIMESTAMP_TZ_TO_TEXT,
          TIMESTAMP_NS_TO_TEXT,
          TIMESTAMP_MS_TO_TEXT,
          TIMESTAMP_SEC_TO_TEXT,
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_EXTRACT,
          REGEXP_EXTRACT_ALL,
          REGEXP_SPLIT_TO_ARRAY,
          CONCAT,
          CONCAT_WS,
          STRING_SPLIT,
          LEVENSHTEIN,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          COLLECT,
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
          PATTERN_PACK,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES,
          OFFSET,
          PROPERTIES_PACK ->
          false;
    };
  }

  /** Whether this is a struct, map or union function, or a path function. */
  public boolean isNested() {
    return switch (this) {
      case LABEL,
          PATTERN_PACK,
          PROPERTIES_PACK,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          true;
      case UNIMPLEMENTED,
          PLUGIN,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          NOT,
          IS_NOT_NULL,
          OR,
          IS_NULL,
          ADD,
          SUBTRACT,
          MULTIPLY,
          DIVIDE,
          MODULO,
          NEGATE,
          CAST_TO_INT64,
          CAST_TO_INT32,
          CAST_TO_INT16,
          CAST_TO_INT8,
          CAST_TO_UINT64,
          CAST_TO_UINT32,
          CAST_TO_UINT16,
          CAST_TO_UINT8,
          POWER,
          ABS,
          FLOOR,
          CEIL,
          DECIMAL_FLOOR,
          DECIMAL_CEIL,
          ROUND,
          SIGN,
          SQRT,
          CBRT,
          LN,
          LOG10,
          LOG2,
          SIN,
          COS,
          TAN,
          COT,
          ASIN,
          ACOS,
          ATAN,
          ATAN2,
          DEGREES,
          RADIANS,
          EVEN,
          GAMMA,
          LGAMMA,
          FACTORIAL,
          PI,
          BITWISE_AND,
          BITWISE_OR,
          BITWISE_XOR,
          BITSHIFT_LEFT,
          BITSHIFT_RIGHT,
          XOR,
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
          CAST_TO_BOOL,
          DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DATE_DIFF,
          TIMESTAMP_DIFF,
          TEMPORAL_PART,
          TEMPORAL_SECOND_PART,
          INTERVAL_PART,
          INTERVAL_SECOND_PART,
          TEMPORAL_TRUNC,
          LAST_DAY,
          MAKE_DATE,
          ZONE_HANDLE,
          MONTHS_BETWEEN,
          NEXT_DAY,
          MAKE_TIMESTAMP,
          FROM_EPOCH,
          TO_EPOCH,
          UNIX_DATE,
          DATE_FROM_UNIX_DATE,
          INTERVAL_OF,
          TIME_BUCKET,
          INSTANT_TO_LOCAL,
          LOCAL_TO_INSTANT,
          INSTANT_ADD_INTERVAL,
          INSTANT_SUBTRACT_INTERVAL,
          INSTANT_TRUNC,
          IS_NOT_FINITE,
          FROM_EPOCH_SECONDS,
          DAY_NAME,
          MONTH_NAME,
          INTERVAL_TO_TEXT,
          TEXT_TO_INTERVAL,
          FORMAT_LOCAL,
          FORMAT_INSTANT,
          PARSE_DATE_PATTERN,
          PARSE_INSTANT_PATTERN,
          PARSE_DATE_DEFAULT,
          PARSE_INSTANT_DEFAULT,
          PARSE_TIMESTAMP_TEXT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          CAST_TO_DECIMAL,
          DECIMAL_UPSCALE,
          DECIMAL_DOWNSCALE,
          CAST_FROM_DECIMAL,
          DECIMAL_EQUALS,
          DECIMAL_NOT_EQUALS,
          DECIMAL_LESS_THAN,
          DECIMAL_LESS_THAN_EQUALS,
          DECIMAL_GREATER_THAN,
          DECIMAL_GREATER_THAN_EQUALS,
          CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ,
          CONTAINS,
          STARTS_WITH,
          ENDS_WITH,
          LOWER,
          UPPER,
          INITCAP,
          TRIM,
          LTRIM,
          RTRIM,
          REPEAT,
          REPLACE,
          LPAD,
          RPAD,
          SUBSTRING,
          LEFT,
          RIGHT,
          REVERSE,
          STRING_EXTRACT,
          STRING_LIST_EXTRACT,
          STRING_SIZE,
          SPLIT_PART,
          BLOB_TO_TEXT,
          TEXT_TO_BLOB,
          UUID_TO_TEXT,
          CAST_TO_STRING,
          DECIMAL_TO_TEXT,
          DATE_TO_TEXT,
          TIMESTAMP_TO_TEXT,
          TIMESTAMP_TZ_TO_TEXT,
          TIMESTAMP_NS_TO_TEXT,
          TIMESTAMP_MS_TO_TEXT,
          TIMESTAMP_SEC_TO_TEXT,
          TEXT_TO_UUID,
          COPY_TEXT,
          OCTET_LENGTH,
          DECODE,
          REGEXP_FULL_MATCH,
          REGEXP_MATCHES,
          REGEXP_REPLACE,
          REGEXP_EXTRACT,
          REGEXP_EXTRACT_ALL,
          REGEXP_SPLIT_TO_ARRAY,
          CONCAT,
          CONCAT_WS,
          STRING_SPLIT,
          LEVENSHTEIN,
          TO_DATE,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          COLLECT,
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
          LIST_SORT,
          LIST_REVERSE_SORT,
          LIST_DISTINCT,
          LIST_UNIQUE,
          LIST_ANY_VALUE,
          LIST_HAS_ALL,
          LIST_HAS_ANY,
          LIST_MIN,
          LIST_MAX,
          LIST_SUM,
          LIST_PRODUCT,
          LIST_TO_STRING,
          LIST_REDUCE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          OFFSET ->
          false;
    };
  }

  /**
   * Whether this is a string function or a text function. Its constants evaluate through the
   * execution engine, the one definition of each function, instead of a binder folding rule.
   */
  public boolean isText() {
    return this == STARTS_WITH
        || this == ENDS_WITH
        || this == STRING_SIZE
        || this == TEXT_TO_UUID
        || this == OCTET_LENGTH
        || this == REGEXP_FULL_MATCH
        || this == REGEXP_MATCHES
        || this == REGEXP_EXTRACT_ALL
        || this == REGEXP_SPLIT_TO_ARRAY
        || this == STRING_SPLIT
        || this == LEVENSHTEIN
        || computesText();
  }

  /** Whether this is a string function that computes a string. */
  public boolean computesText() {
    return this == LOWER
        || this == UPPER
        || this == INITCAP
        || this == TRIM
        || this == LTRIM
        || this == RTRIM
        || this == REPEAT
        || this == REPLACE
        || this == LPAD
        || this == RPAD
        || this == SUBSTRING
        || this == LEFT
        || this == RIGHT
        || this == REVERSE
        || this == STRING_EXTRACT
        || this == STRING_LIST_EXTRACT
        || this == SPLIT_PART
        || this == BLOB_TO_TEXT
        || this == TEXT_TO_BLOB
        || this == UUID_TO_TEXT
        || this == CAST_TO_STRING
        || this == DECIMAL_TO_TEXT
        || this == DATE_TO_TEXT
        || this == TIMESTAMP_TO_TEXT
        || this == TIMESTAMP_TZ_TO_TEXT
        || this == TIMESTAMP_NS_TO_TEXT
        || this == TIMESTAMP_MS_TO_TEXT
        || this == TIMESTAMP_SEC_TO_TEXT
        || this == COPY_TEXT
        || this == DECODE
        || this == REGEXP_REPLACE
        || this == REGEXP_EXTRACT
        || this == CONCAT
        || this == CONCAT_WS;
  }

  /** Whether this is a regex function. */
  public boolean isRegex() {
    return this == REGEXP_FULL_MATCH
        || this == REGEXP_MATCHES
        || this == REGEXP_REPLACE
        || this == REGEXP_EXTRACT
        || this == REGEXP_EXTRACT_ALL
        || this == REGEXP_SPLIT_TO_ARRAY;
  }

  /** Whether the function takes any number of arguments, as native {@code isVarLength}. */
  public boolean isVarLength() {
    return this == LIST_CREATION
        || this == ARRAY_VALUE
        || this == CONCAT
        || this == CONCAT_WS
        || this == STRUCT_PACK
        || this == PATTERN_PACK
        || this == PATH_PACK
        || this == PROPERTIES_PACK;
  }

  /**
   * Whether a kernel of this implementation evaluates an overload registered with {@code
   * registered}: the same implementation, or the decimal kernel the physical mapper chooses for it
   * from the call's logical types ({@link KernelDescriptors#forTypes}).
   */
  public boolean evaluates(ScalarImplementation registered) {
    if (this == registered) {
      return true;
    }
    if (this == DECIMAL_ADD) {
      return registered == ADD;
    }
    if (this == DECIMAL_SUBTRACT) {
      return registered == SUBTRACT;
    }
    if (this == DECIMAL_MULTIPLY || this == DECIMAL_MULTIPLY_CAPPED) {
      return registered == MULTIPLY;
    }
    if (this == DECIMAL_DIVIDE) {
      return registered == DIVIDE;
    }
    if (this == DECIMAL_MODULO) {
      return registered == MODULO;
    }
    if (this == DECIMAL_UPSCALE || this == DECIMAL_DOWNSCALE) {
      return registered == CAST_TO_DECIMAL;
    }
    if (isScaledComparison()) {
      return registered == comparisonOfScaled();
    }
    // Every cast to a non-decimal numeric type reads a decimal through CAST_FROM_DECIMAL.
    return this == CAST_FROM_DECIMAL
        && registered.name().startsWith("CAST_TO_")
        && registered != CAST_TO_DECIMAL
        && !registered.isTemporalCast();
  }

  /** Whether this is one of the six comparisons {@code EQUALS} to {@code GREATER_THAN_EQUALS}. */
  public boolean isComparison() {
    for (ScalarImplementation comparison : COMPARISONS) {
      if (comparison == this) {
        return true;
      }
    }
    return false;
  }

  /** Whether this is one of the {@code DECIMAL_*} comparisons of values at different scales. */
  public boolean isScaledComparison() {
    for (ScalarImplementation scaled : SCALED_COMPARISONS) {
      if (scaled == this) {
        return true;
      }
    }
    return false;
  }

  /**
   * The comparison a {@code DECIMAL_*} comparison refines.
   *
   * @throws IllegalStateException for any other implementation
   */
  public ScalarImplementation comparisonOfScaled() {
    ScalarImplementation[] scaled = SCALED_COMPARISONS;
    for (int i = 0; i < scaled.length; i++) {
      if (scaled[i] == this) {
        return COMPARISONS[i];
      }
    }
    throw new IllegalStateException(this + " is no scaled comparison");
  }

  /**
   * The {@code DECIMAL_*} refinement of a comparison.
   *
   * @throws IllegalStateException for any other implementation
   */
  public ScalarImplementation scaledComparison() {
    for (int i = 0; i < COMPARISONS.length; i++) {
      if (COMPARISONS[i] == this) {
        return SCALED_COMPARISONS[i];
      }
    }
    throw new IllegalStateException(this + " is no comparison");
  }

  /**
   * Whether this is a cast to {@code DATE} or a timestamp type, whose kernel depends on the source
   * and target logical types ({@link KernelDescriptors#temporalCast}).
   */
  public boolean isTemporalCast() {
    return this == CAST_TO_DATE
        || this == CAST_TO_TIMESTAMP
        || this == CAST_TO_TIMESTAMP_SEC
        || this == CAST_TO_TIMESTAMP_MS
        || this == CAST_TO_TIMESTAMP_NS
        || this == CAST_TO_TIMESTAMP_TZ;
  }

  /**
   * Whether the kernel is chosen by the call's result type besides its operands' physical types:
   * the list sums and products, whose one {@code LIST} operand does not tell the element type.
   */
  public boolean choosesKernelByResult() {
    return this == LIST_SUM || this == LIST_PRODUCT;
  }

  /** Whether the function's second argument is a lambda, as native {@code isListLambda}. */
  public boolean isListLambda() {
    return this == LIST_TRANSFORM || this == LIST_FILTER || this == LIST_REDUCE || isQuantifier();
  }

  /**
   * Whether this is one of the list quantifiers {@code ALL}, {@code ANY}, {@code NONE}, {@code
   * SINGLE}.
   */
  public boolean isQuantifier() {
    return this == QUANTIFIER_ALL
        || this == QUANTIFIER_ANY
        || this == QUANTIFIER_NONE
        || this == QUANTIFIER_SINGLE;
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
