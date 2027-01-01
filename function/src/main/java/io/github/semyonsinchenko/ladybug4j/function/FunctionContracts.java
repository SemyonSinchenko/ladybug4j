package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code function} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class FunctionContracts {

  /** Explicit function-kind vocabulary with stable codes. */
  public static final SupportEntry FUNCTION_KIND =
      implemented(
          "function",
          "FunctionKind",
          "LBJ-function-kind",
          Set.of(),
          "explicit stable codes 10-40; native numeric encodings are fixture-established "
              + "in later stages");

  /** Retained bounded byte-string views. */
  public static final SupportEntry BYTE_STRING_VIEW =
      implemented(
          "function",
          "ByteStringView",
          "LBJ-function-byte-string-view",
          Set.of(StateOwnership.BATCH_LOCAL),
          "retained lease plus checked byte offset and length");

  /** Immutable encoded UTF-8 literal. */
  public static final SupportEntry UTF8_CONSTANT =
      implemented(
          "function",
          "Utf8Constant",
          "LBJ-function-utf8-constant",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one immutable UTF-8 encoding with native hash");

  /** Shared literal constant pool. */
  public static final SupportEntry UTF8_CONSTANT_POOL =
      implemented(
          "function",
          "Utf8ConstantPool",
          "LBJ-function-utf8-constant-pool",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "plan-owned immutable encoding per distinct literal");

  /** Scalar native-compatible byte-string semantics. */
  public static final SupportEntry STRING_KERNELS =
      implemented(
          "function",
          "StringKernels",
          "LBJ-function-string-kernels",
          Set.of(),
          "v0.22.1 equality, inequality, byte length, contains (every value contains the empty"
              + " needle, beyond native, whose v0.22.1 result is false), and native hash");

  /** Dictionary-aware predicate evaluation. */
  public static final SupportEntry DICTIONARY_STRING_FILTER =
      implemented(
          "function",
          "DictionaryStringFilter",
          "LBJ-function-dictionary-string-filter",
          Set.of(),
          "evaluate each referenced readable dictionary entry once into caller-owned vector"
              + " output");

  /** Evaluation-local deterministic string metrics. */
  public static final SupportEntry STRING_KERNEL_METRICS =
      implemented(
          "function",
          "StringKernelMetrics",
          "LBJ-function-string-kernel-metrics",
          Set.of(StateOwnership.WORKER_LOCAL),
          "dictionary rows evaluated, bytes, comparisons avoided, and fallbacks with their reason");

  /** Native string functions over UTF-8 byte ranges. */
  public static final SupportEntry TEXT_FUNCTIONS =
      implemented(
          "function",
          "TextFunctions",
          "LBJ-function-text-functions",
          Set.of(),
          "v0.22.1 STARTS_WITH, ENDS_WITH, LOWER, UPPER, INITCAP, TRIM, LTRIM, RTRIM, REPEAT,"
              + " REPLACE, LPAD, RPAD, SPLIT_PART, SUBSTR, LEFT, RIGHT, REVERSE, ARRAY_EXTRACT, and"
              + " SIZE and LIST_EXTRACT over STRING, counting grapheme clusters, a CR LF pair being"
              + " one, and extracting the empty string past either end (beyond native, which"
              + " counts CR LF as two in an ASCII string and clamps extraction); invalid UTF-8"
              + " fails case mapping for every invalid sequence and segments as one cluster per"
              + " byte; CONCAT and CONCAT_WS skip"
              + " null arguments, STRING_SPLIT (STR_SPLIT, STRING_TO_ARRAY) splits as SPLIT_PART,"
              + " and LEVENSHTEIN counts bytes");

  /** Native regex functions over SafeRE, with java.util.regex syntax. */
  public static final SupportEntry REGEX_FUNCTIONS =
      implemented(
          "function",
          "RegexFunctions",
          "LBJ-function-regex-functions",
          Set.of(),
          "v0.22.1 REGEXP_FULL_MATCH (and =~), REGEXP_MATCHES, REGEXP_REPLACE, REGEXP_EXTRACT,"
              + " REGEXP_EXTRACT_ALL and REGEXP_SPLIT_TO_ARRAY with native's rewrite, empty-match"
              + " and invalid-pattern rules; a pattern is unescaped once, a literal by the"
              + " string-literal rule (beyond native, which halves backslash pairs again); patterns"
              + " use the java.util.regex syntax of"
              + " SafeRE (as Neo4j's =~), not native's RE2 syntax, and compile once per evaluator"
              + " and pattern text; without the optional regex module every regex call fails while"
              + " binding");

  /** Native text forms of BLOB, UUID and the scalar types, and native's parsing of STRING casts. */
  public static final SupportEntry BLOB_UUID_TEXT =
      implemented(
          "function",
          "BlobUuidText",
          "LBJ-function-blob-uuid-text",
          Set.of(),
          "v0.22.1 Blob::toString and fromString with native's conversion messages, and"
              + " UUID::toString and fromString over the stored INT128 with its top bit flipped;"
              + " CastToString of BOOL, every integer width, INT128, UINT128, FLOAT (widened) and"
              + " DOUBLE (%f, the exact value rounded half-even), DECIMAL(p, s) with its trailing"
              + " zeros, DATE with its (BC) suffix and the timestamp types, written without"
              + " allocation (IntegerText, ValueText); the casts of STRING to BOOL, the integers,"
              + " DECIMAL(p, s) (rounded by the first dropped digit, half away from zero), FLOAT"
              + " and DOUBLE (correctly rounded, Eisel-Lemire with the JDK parser for the rare text"
              + " longer than 19 digits it cannot decide) with native's grammar and conversion"
              + " messages (TextToNumber); native's acceptance of a lone sign or point, a second"
              + " point and trailing text in decimal text is a recorded defect, not copied");

  /** Native utf8proc 2.4.0 case and grapheme tables. */
  public static final SupportEntry UTF8PROC_TABLES =
      implemented(
          "function",
          "Utf8procTables",
          "LBJ-function-utf8proc-tables",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "case mappings and grapheme boundary classes of Unicode 12.1.0 generated from the"
              + " pinned third_party/utf8proc, with utf8proc's grapheme break rules");

  /** ASCII case mapping by byte and by eight-byte word. */
  public static final SupportEntry ASCII_CASE =
      implemented(
          "function",
          "AsciiCase",
          "LBJ-function-ascii-case",
          Set.of(),
          "the C locale's ASCII tolower/toupper, one byte at a time and eight bytes at a time over"
              + " a run known to be ASCII");

  /** List query parameter values. */
  public static final SupportEntry LIST_CONSTANT =
      implemented(
          "function",
          "ListConstant",
          "LBJ-function-list-constant",
          Set.of(),
          "list parameter values of BOOL, INT64, DOUBLE or STRING leaves at any depth, typed as"
              + " native lbug_value_create_list types them and held as primitive arrays per level");

  /** Deferred code-point and collation string operations. */
  public static final SupportEntry UNSUPPORTED_STRING_OPERATIONS =
      placeholder(
          "function", "UnsupportedStringOperations", "LBJ-function-unsupported-string-operations");

  /** One function catalog entry with its ordered native overloads. */
  public static final SupportEntry FUNCTION_DESCRIPTOR =
      implemented(
          "function",
          "FunctionDescriptor",
          "LBJ-function-descriptor",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "upper-cased native name, kind, and native-ordered overloads with v0.22.1 cost "
              + "matching, aggregate exact/DISTINCT matching, and mismatch messages");

  /** One native rewrite function set: ordered parameter-type lists without a return type. */
  public static final SupportEntry REWRITE_FUNCTION_SET =
      implemented(
          "function",
          "RewriteFunctionSet",
          "LBJ-function-rewrite-function-set",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "upper-cased native name and native-ordered parameter-type lists with v0.22.1 cost "
              + "matching, best-match tie-break, and mismatch messages without a return type");

  /** One overload with its semantic, effect, and code-generation metadata. */
  public static final SupportEntry FUNCTION_OVERLOAD =
      implemented(
          "function",
          "FunctionOverload",
          "LBJ-function-overload",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "parameter and return types, DISTINCT flag, null rule, determinism, side effects, "
              + "error behavior, scalar implementation, vector capability, and ABI version");

  /** The built-in registry of the benchmark function subset. */
  public static final SupportEntry FUNCTION_LIBRARY =
      implemented(
          "function",
          "FunctionLibrary",
          "LBJ-function-library",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the function-library extension interface: a named, versioned set of function"
              + " descriptors; the built-in functions are the first library of every registry,"
              + " plugin libraries add scalar and aggregate functions after them, registered per"
              + " database");

  public static final SupportEntry BUILT_IN_FUNCTIONS =
      implemented(
          "function",
          "BuiltInFunctions",
          "LBJ-function-built-in-functions",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the built-in functions as the first function library, versioned by the registry"
              + " version");

  public static final SupportEntry SCALAR_DEFINITION =
      implemented(
          "function",
          "ScalarDefinition",
          "LBJ-function-scalar-definition",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "a plugin scalar overload's per-value definition: a method handle over the carriers of"
              + " INT64, INT32, DOUBLE and FLOAT, at most three parameters, null in null out,"
              + " evaluated row by row by the generic plugin kernel and never fused or folded");

  public static final SupportEntry AGGREGATE_DEFINITION =
      implemented(
          "function",
          "AggregateDefinition",
          "LBJ-function-aggregate-definition",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "a plugin aggregate overload's definitions over one argument: initial, update, combine"
              + " and finish method handles over a fixed-width state of a supported carrier, kept"
              + " in the aggregate operator's state columns and spilled with them; nulls skipped,"
              + " null over no value, interpreted only");

  public static final SupportEntry PLUGIN_HANDLES =
      implemented(
          "function",
          "PluginHandles",
          "LBJ-function-plugin-handles",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the engine's calling convention for plugin definitions: values as long bits, read and"
              + " written in the little-endian vector layouts of INT64, INT32, DOUBLE and FLOAT");

  public static final SupportEntry FUNCTION_IMPLEMENTATION =
      implemented(
          "function",
          "FunctionImplementation",
          "LBJ-function-implementation",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "what evaluates an overload: a built-in scalar implementation or a plugin's scalar"
              + " definition");

  public static final SupportEntry FUNCTION_REGISTRY =
      implemented(
          "function",
          "FunctionRegistry",
          "LBJ-function-registry",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 comparisons over INTERNAL_ID, BOOL, INT64, STRING, DATE, and query-admitted"
              + " LIST, ARRAY, STRUCT, MAP and UNION values (struct or union names differing below"
              + " the top level unsupported); the struct, map and union functions STRUCT_PACK,"
              + " STRUCT_EXTRACT (over STRUCT, NODE and REL values), MAP, MAP_EXTRACT/ELEMENT_AT,"
              + " MAP_KEYS, MAP_VALUES, SIZE/CARDINALITY over MAP, UNION_VALUE, UNION_TAG, and"
              + " UNION_EXTRACT; the list functions LIST_CREATION, ARRAY_VALUE, SIZE/CARDINALITY,"
              + " LIST_EXTRACT/LIST_ELEMENT, LIST_SLICE/ARRAY_SLICE,"
              + " LIST_CONTAINS/LIST_HAS/ARRAY_CONTAINS/ARRAY_HAS,"
              + " LIST_POSITION/LIST_INDEXOF/ARRAY_POSITION/ARRAY_INDEXOF,"
              + " LIST_CONCAT/LIST_CAT/ARRAY_CONCAT/ARRAY_CAT,"
              + " LIST_APPEND/ARRAY_APPEND/ARRAY_PUSH_BACK,"
              + " LIST_PREPEND/ARRAY_PREPEND/ARRAY_PUSH_FRONT, LIST_REVERSE, RANGE over every"
              + " integer width, LIST_TRANSFORM, LIST_FILTER, LIST_REDUCE, LIST_SORT,"
              + " LIST_REVERSE_SORT, LIST_DISTINCT, LIST_UNIQUE, LIST_ANY_VALUE, LIST_HAS_ALL,"
              + " LIST_HAS_ANY, LIST_MIN, LIST_MAX, LIST_SUM and LIST_PRODUCT over integer and"
              + " floating elements (overflow fails), LIST_TO_STRING over STRING elements, and the"
              + " quantifiers ALL, ANY, None and Single, LIST_CONTAINS and the quantifiers"
              + " three-valued over null elements and predicates (beyond native), with native"
              + " overload order (string overloads, and RANGE over other integers, unimplemented);"
              + " the path functions NODES, RELS/RELATIONSHIPS, IS_TRAIL, IS_ACYCLIC, the"
              + " two-argument PROPERTIES, the one-argument PROPERTIES of a node, relationship or"
              + " struct value through its internal PROPERTIES_PACK kernel, and OFFSET of an"
              + " internal ID; three-valued AND, OR and NOT, IS_NULL, IS_NOT_NULL, CONTAINS,"
              + " TO_DATE/DATE, + - * / % ^ and NEGATE with every native overload in native order"
              + " and native's + mismatch message (the overloads of + - * / % and NEGATE over every"
              + " integer width from INT8 to UINT64 and SERIAL implemented), the CAST and"
              + " TO_<integer> casts between those types and from STRING, CAST and TO_BOOL from"
              + " STRING, COUNT, COUNT(DISTINCT), COUNT_STAR, SUM"
              + " over the signed integer widths and SERIAL, AVG over every integer width and"
              + " SERIAL, and MIN and MAX over BOOL, every integer width, SERIAL, DATE, and STRING,"
              + " each aggregate with its DISTINCT form and native result type; INT128, UINT128 and"
              + " DECIMAL(p, s) comparisons, + - * / % and NEGATE (decimal / as native's DOUBLE"
              + " overload), CAST, TO_INT128 and TO_UINT128 among the integer, decimal and floating"
              + " types, SUM, AVG, MIN and MAX over INT128 and UINT128, SUM over the unsigned"
              + " widths, and COUNT over DECIMAL beyond native; INTERVAL comparisons by the"
              + " normalized rule, MIN and MAX, TO_INTERVAL/INTERVAL/DURATION over a STRING"
              + " constant, + and - over INTERVAL, DATE and TIMESTAMP, DATE - DATE, TIMESTAMP -"
              + " TIMESTAMP, / by INT64 and, beyond native, * by INT64 in both orders, every"
              + " overflow an error; other native overloads registered unimplemented; the ID"
              + " rewrite over node and relationship patterns, the LENGTH rewrite over paths and"
              + " the COST rewrite's native message; native function name list");

  /** Native implicit-cast cost and type-combination rules. */
  public static final SupportEntry CAST_RULES =
      implemented(
          "function",
          "CastRules",
          "LBJ-function-cast-rules",
          Set.of(),
          "v0.22.1 getCastCost, tryGetMaxLogicalType, and hasImplicitCast for types without "
              + "extra type information; tryGetMaxLogicalType over lists, arrays, structs (equal "
              + "field names in order), maps, and native type equality, which ignores struct field "
              + "names; differing unions fail with native's Union casting is not supported");

  /** Native struct and union field lookup by name. */
  public static final SupportEntry NESTED_FIELDS =
      implemented(
          "function",
          "NestedFields",
          "LBJ-function-nested-fields",
          Set.of(),
          "v0.22.1 StructTypeInfo::getStructFieldIdx: the first field whose utf8proc upper-cased "
              + "name equals the upper-cased key; a union's tag is field 0");

  /** Native argument-mismatch failure. */
  public static final SupportEntry FUNCTION_MISMATCH_EXCEPTION =
      implemented(
          "function",
          "FunctionMismatchException",
          "LBJ-function-mismatch-exception",
          Set.of(),
          "exact v0.22.1 getFunctionMatchFailureMsg text");

  /** Overload null-propagation rules. */
  public static final SupportEntry NULL_RULE =
      implemented(
          "function",
          "NullRule",
          "LBJ-function-null-rule",
          Set.of(),
          "explicit stable codes 10-40");

  /** Overload determinism. */
  public static final SupportEntry DETERMINISM =
      implemented(
          "function",
          "Determinism",
          "LBJ-function-determinism",
          Set.of(),
          "explicit stable codes 10-20");

  /** Overload side effects. */
  public static final SupportEntry SIDE_EFFECT =
      implemented(
          "function",
          "SideEffect",
          "LBJ-function-side-effect",
          Set.of(),
          "explicit stable codes 10-20");

  /** Overload error behavior. */
  public static final SupportEntry ERROR_BEHAVIOR =
      implemented(
          "function",
          "ErrorBehavior",
          "LBJ-function-error-behavior",
          Set.of(),
          "explicit stable codes 10-30");

  /** Per-value implementation identities. */
  public static final SupportEntry SCALAR_IMPLEMENTATION =
      implemented(
          "function",
          "ScalarImplementation",
          "LBJ-function-scalar-implementation",
          Set.of(),
          "explicit stable codes 0-64 for the benchmark implementations and the aggregates");

  /** Vector execution capabilities. */
  public static final SupportEntry VECTOR_CAPABILITY =
      implemented(
          "function",
          "VectorCapability",
          "LBJ-function-vector-capability",
          Set.of(),
          "explicit stable codes 10-30");

  /** Per-value benchmark function semantics. */
  public static final SupportEntry SCALAR_FUNCTIONS =
      implemented(
          "function",
          "ScalarFunctions",
          "LBJ-function-scalar-functions",
          Set.of(),
          "v0.22.1 per-value comparisons over INT64, DATE, BOOL, INTERNAL_ID, and byte strings, "
              + "three-valued AND, OR and NOT, CONTAINS, IS_NULL, IS_NOT_NULL, and checked INT64 "
              + "arithmetic with native overflow and zero-divisor errors for constant folding");

  /** Per-value integer operations of every width, for constant folding. */
  public static final SupportEntry INTEGER_SCALARS =
      implemented(
          "function",
          "IntegerScalars",
          "LBJ-function-integer-scalars",
          Set.of(),
          "v0.22.1 checked + - * / %, negation, comparisons and casts over every integer width from"
              + " INT8 to UINT64 and SERIAL, through the width's definitions, with native overflow"
              + " and zero-divisor errors (unsigned negation checked with the subtraction message,"
              + " beyond native), for constant folding");

  /** The value ranges of the integer types with kernels. */
  public static final SupportEntry INTEGER_RANGES =
      implemented(
          "function",
          "IntegerRanges",
          "LBJ-function-integer-ranges",
          Set.of(),
          "the minimum, maximum and signedness of every integer width from INT8 to UINT64 and"
              + " SERIAL");

  /** Native %f text of floating values. */
  public static final SupportEntry FLOATING_TEXT =
      implemented(
          "function",
          "FloatingText",
          "LBJ-function-floating-text",
          Set.of(),
          "v0.22.1 std::to_string of FLOAT and DOUBLE values: exact binary value rounded half-even"
              + " to six places, signed zero, inf and nan with the sign bit");

  /** Native's DECIMAL(p, s) name in decimal failure messages. */
  public static final SupportEntry DECIMAL_TEXT =
      implemented(
          "function",
          "DecimalText",
          "LBJ-function-decimal-text",
          Set.of(),
          "v0.22.1 DECIMAL(p, s) type name read back from a decimal kernel's bound and factor,"
              + " on the failure path only");

  /** Per-value 128-bit and decimal operations for constant folding. */
  public static final SupportEntry EXACT_SCALARS =
      implemented(
          "function",
          "ExactScalars",
          "LBJ-function-exact-scalars",
          Set.of(),
          "INT128, UINT128 and decimal casts, arithmetic, negation and comparison of one constant"
              + " through the kernel definitions, with native's messages, and, beyond native, the"
              + " exact comparison of two mismatched exact types, exact INT128_MIN results, checked"
              + " UINT128 negation and INT128-backed decimals cast to UINT128");

  /** Per-value floating operations for constant folding. */
  public static final SupportEntry FLOATING_SCALARS =
      implemented(
          "function",
          "FloatingScalars",
          "LBJ-function-floating-scalars",
          Set.of(),
          "v0.22.1 FLOAT and DOUBLE + - * / %, negation, ^, the casts between integer and floating"
              + " types with native overflow messages (a floating value rounds before its range"
              + " check, beyond native), and INT128 constants to floating types,"
              + " through the floating definitions, for constant folding");

  /** Native fmod and pow over the floating types. */
  public static final SupportEntry FLOATING_MATH =
      implemented(
          "function",
          "FloatingMath",
          "LBJ-function-floating-math",
          Set.of(),
          "v0.22.1 x86-64 C fmod over FLOAT and DOUBLE and glibc pow over DOUBLE, with their NaN"
              + " results and C99 special cases; finite pow results may differ by one ulp");

  /** Native date parsing and rendering. */
  public static final SupportEntry DATE_PARSER =
      implemented(
          "function",
          "DateParser",
          "LBJ-function-date-parser",
          Set.of(),
          "v0.22.1 Date::fromCString/tryConvertDate over byte arrays and segment ranges, "
              + "isValid, and toString with native conversion messages");

  /** Native timestamp parsing and rendering. */
  public static final SupportEntry TIMESTAMP_TEXT =
      implemented(
          "function",
          "TimestampText",
          "LBJ-function-timestamp-text",
          Set.of(),
          "v0.22.1 Timestamp::fromCStringLocal (TIMESTAMP) and tryConvertTimestamp"
              + " (TIMESTAMP_SEC, _MS, _NS, _TZ) over byte arrays and segment ranges, and"
              + " TypeUtils::toString of the five timestamp types; a UTC offset in the text is"
              + " applied for every timestamp type, TIMESTAMP included (beyond native, whose"
              + " TIMESTAMP parser ignores it); a value native wraps fails with native's parse or"
              + " multiplication message");

  /** Native interval parsing and rendering. */
  public static final SupportEntry INTERVAL_TEXT =
      implemented(
          "function",
          "IntervalText",
          "LBJ-function-interval-text",
          Set.of(),
          "v0.22.1 Interval::fromCString and IntervalToStringCast with native's messages; the"
              + " text of micros at INT64_MIN is defined (beyond native, which cannot negate it)");

  /** Spark datetime patterns. */
  public static final SupportEntry DATETIME_PATTERN =
      implemented(
          "function",
          "DatetimePattern",
          "LBJ-function-datetime-pattern",
          Set.of(),
          "Spark 4.0.1 datetime patterns for formatting and parsing, without allocation per value,"
              + " rejecting the letters Spark rejects, and Spark's cast grammar for text to DATE"
              + " and to a timestamp");

  /** Bind-time folding of the casts among DATE and the timestamp types. */
  public static final SupportEntry TIMESTAMP_SCALARS =
      implemented(
          "function",
          "TimestampScalars",
          "LBJ-function-timestamp-scalars",
          Set.of(),
          "v0.22.1 casts among DATE, TIMESTAMP, TIMESTAMP_SEC, _MS, _NS and _TZ of one constant"
              + " through the cast definitions, with native's truncation and floor; an overflowing"
              + " multiplication fails with native's checked INT64 message, where native wraps");

  /** Native conversion failure raised by function evaluation. */
  public static final SupportEntry FUNCTION_CONVERSION_EXCEPTION =
      implemented(
          "function",
          "FunctionValueException",
          "LBJ-function-conversion-exception",
          Set.of(),
          "native ConversionException text with the client prefix");

  /** Versioned execution facts of one implemented kernel. */
  public static final SupportEntry KERNEL_DESCRIPTOR =
      implemented(
          "function",
          "KernelDescriptor",
          "LBJ-function-kernel-descriptor",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "per-value definition method, physical input and output types, null rule, error"
              + " behavior, side effect, vector capability, relative cost, kernel version, kernel"
              + " ABI version, the reason against fusion (empty when fusable), native source, and"
              + " the decimal constants after the value arguments");

  /** A decimal definition's trailing constant. */
  public static final SupportEntry KERNEL_CONSTANT =
      implemented(
          "function",
          "KernelConstant",
          "LBJ-function-kernel-constant",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "precision bound 10^p, rescaling factor 10^k and source scale of a decimal kernel, one"
              + " long argument each, two words when the computation is 128-bit");

  /** The per-value definition method a descriptor names. */
  public static final SupportEntry KERNEL_METHOD =
      implemented(
          "function",
          "KernelMethod",
          "LBJ-function-kernel-method",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "definition owner and method names, with NONE for a descriptor without a definition");

  /** The fixed table of every implemented kernel's descriptor. */
  public static final SupportEntry KERNEL_DESCRIPTORS =
      implemented(
          "function",
          "KernelDescriptors",
          "LBJ-function-kernel-descriptors",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one descriptor per implemented overload's physical types: the six comparisons over BOOL,"
              + " every integer width from INT8 to UINT64 (SERIAL as INT64, DATE as INT32), STRING,"
              + " INTERNAL_ID, LIST, and ARRAY, AND, OR, NOT, IS_NULL, IS_NOT_NULL, CONTAINS,"
              + " TO_DATE, the checked + - * / % and NEGATE and the casts of every integer width,"
              + " the list kernels per list form and element physical type, each naming its fusion"
              + " boundary, RANGE over every integer width, COUNT, COUNT_STAR, SUM over the signed"
              + " widths, AVG over every integer width, and MIN and MAX over BOOL, every integer"
              + " width, and STRING; for FLOAT and DOUBLE the six comparisons, unchecked + - * / %"
              + " and NEGATE, ^ over DOUBLE, the casts between integer and floating types, COUNT,"
              + " SUM, AVG, MIN, and MAX; for INT128 and UINT128 the six comparisons, checked + - *"
              + " / % and NEGATE, the casts to and from the integer, floating and decimal types,"
              + " SUM, AVG, MIN, and MAX, and SUM over the unsigned widths; for DECIMAL, per"
              + " physical width, the six comparisons, + - * % and NEGATE, the casts to and from"
              + " the integer, floating and decimal types, and COUNT, with the precision bound and"
              + " rescaling factor as kernel constants; and, beyond native, the six exact"
              + " comparisons of INT128 with UINT128 either way round and of two INT128-backed"
              + " values at different scales, with the operands' scale factors as kernel"
              + " constants");

  /** Native vector key hashing. */
  public static final SupportEntry VECTOR_HASH_FUNCTIONS =
      implemented(
          "function",
          "VectorHashFunctions",
          "LBJ-function-vector-hash-functions",
          Set.of(),
          "v0.22.1 computeHash and left-to-right combineHash over selected BOOL, INT8-INT64,"
              + " UINT8-UINT64, FLOAT, DOUBLE, STRING, and INTERNAL_ID keys through"
              + " HashDefinitions; null keys hash to NULL_HASH; a Vector API path for null-free"
              + " INTERNAL_ID keys over ALL or dense bitmask selections, enabled by default only on"
              + " the measured machine and never without the Vector API module");

  /** Native key equality over position pairs. */
  public static final SupportEntry VECTOR_KEY_EQUALITY =
      implemented(
          "function",
          "VectorKeyEquality",
          "LBJ-function-vector-key-equality",
          Set.of(),
          "v0.22.1 equality of BOOL, INT8-INT64, UINT8-UINT64, FLOAT, DOUBLE, STRING, and"
              + " INTERNAL_ID keys at position pairs through ComparisonDefinitions, under the"
              + " caller's join equality (nulls and NaNs match nothing) or grouping equality (null"
              + " equals null, every NaN equals every NaN, beyond native)");

  /** The one scalar native key hash. */
  public static final SupportEntry KEY_HASH =
      implemented(
          "function",
          "HashDefinitions",
          "LBJ-function-key-hash",
          Set.of(),
          "v0.22.1 Hash and CombineHash per overload: murmurhash64 of Booleans and of integers"
              + " sign- or zero-extended to 64 bits, of FLOAT and DOUBLE bits with both zeros"
              + " hashing as 0 and every NaN as the canonical NaN (beyond native, which hashes raw"
              + " NaN bits), internal IDs as mm(offset) ^ mm(tableId), the native string hash,"
              + " and NULL_HASH; used by the vector hash kernels, the hash table, and the hash"
              + " join");

  /** The one scalar native key equality. */
  public static final SupportEntry KEY_EQUALITY =
      implemented(
          "function",
          "ComparisonDefinitions",
          "LBJ-function-key-equality",
          Set.of(),
          "v0.22.1 Equals on valid key values: integers and Booleans by value, FLOAT and DOUBLE "
              + "by IEEE == for joins and, beyond native, with every NaN equal for grouping and "
              + "DISTINCT, strings by bytes, internal IDs by table ID and offset");

  /** Native COUNT and COUNT_STAR batch inputs. */
  public static final SupportEntry COUNT_INPUTS =
      implemented(
          "function",
          "CountInputs",
          "LBJ-function-count-inputs",
          Set.of(),
          "v0.22.1 COUNT(*) and COUNT(x) over selected rows times a caller multiplicity, with "
              + "checked overflow; aggregate state stays with the caller");

  /** The implemented aggregate functions. */
  public static final SupportEntry AGGREGATE_KIND =
      implemented(
          "function",
          "AggregateKind",
          "LBJ-function-aggregate-kind",
          Set.of(),
          "COUNT_STAR, COUNT, SUM, AVG, MIN, and MAX resolved from an implemented overload");

  /** The aggregate state columns and their update, combine, and finalize kernels. */
  public static final SupportEntry AGGREGATE_FUNCTION =
      implemented(
          "function",
          "AggregateFunction",
          "LBJ-function-aggregate-function",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 COUNT, COUNT_STAR, SUM over the signed integer widths and INT128, SUM over the"
              + " unsigned widths and UINT128 as a checked UINT128 sum, AVG over every integer"
              + " width, INT128 and UINT128 (unsigned ones in an unsigned 128-bit sum), SUM and AVG"
              + " over FLOAT and DOUBLE as a Neumaier-compensated double sum with each value times"
              + " its multiplicity added as one term, COUNT over DECIMAL beyond native, and MIN and"
              + " MAX over BOOL, every integer width, INT128, UINT128, FLOAT, DOUBLE, and STRING as"
              + " Arrow-layout state columns (int64 counts, int128 sums, validity bitmaps, Utf8View"
              + " string views); per-entry, all-rows, and combine kernels dispatched once per call,"
              + " nulls skipped, multiplicity weighed for COUNT, SUM, and AVG, checked 128-bit sums"
              + " with native overflow text, unsigned-byte string order, and integer AVG as the"
              + " exact quotient rounded once");

  /** Where each entry's aggregate state lives for one batch. */
  public static final SupportEntry AGGREGATE_ENTRIES =
      implemented(
          "function",
          "AggregateEntries",
          "LBJ-function-aggregate-entries",
          Set.of(StateOwnership.WORKER_LOCAL),
          "per-batch region, state-area offset, capacity, row, and string store of each entry,"
              + " borrowed from the caller and never owned");

  /** Out-of-line string state storage. */
  public static final SupportEntry BYTE_STORE =
      implemented(
          "function",
          "ByteStore",
          "LBJ-function-byte-store",
          Set.of(StateOwnership.WORKER_LOCAL),
          "append-only Utf8View data buffers addressed by buffer index and offset, with replaced"
              + " bytes counted as garbage");

  /** Integer AVG finalization arithmetic. */
  public static final SupportEntry EXACT_AVERAGE =
      implemented(
          "function",
          "ExactAverage",
          "LBJ-function-exact-average",
          Set.of(),
          "a 128-bit sum over an int64 count rounded once to double, nearest-even, on primitives;"
              + " native's x87 long double path can differ in the last bit");

  /** An aggregate result outside its range. */
  public static final SupportEntry AGGREGATE_OVERFLOW_EXCEPTION =
      implemented(
          "function",
          "AggregateOverflowException",
          "LBJ-function-aggregate-overflow-exception",
          Set.of(),
          "native INT128 and UINT128 add overflow texts and checked count overflow");

  /** Table functions placeholder. */
  public static final SupportEntry TABLE_FUNCTIONS =
      placeholder("function", "TableFunctions", "LBJ-function-table-functions");

  /** Natively known built-in functions not implemented yet. */
  public static final SupportEntry UNSUPPORTED_BUILTIN =
      placeholder("function", "UnsupportedBuiltin", "LBJ-function-unsupported-builtin");

  /** Loadable extension functions placeholder. */
  public static final SupportEntry EXTENSION_FUNCTIONS =
      placeholder("function", "ExtensionFunctions", "LBJ-function-extension-functions");

  /** Arbitrary user-defined functions placeholder. */
  public static final SupportEntry ARBITRARY_USER_FUNCTIONS =
      placeholder("function", "ArbitraryUserFunctions", "LBJ-function-arbitrary-user-functions");

  private FunctionContracts() {}

  /** Every {@code function} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        FUNCTION_KIND,
        BYTE_STRING_VIEW,
        UTF8_CONSTANT,
        UTF8_CONSTANT_POOL,
        STRING_KERNELS,
        DICTIONARY_STRING_FILTER,
        STRING_KERNEL_METRICS,
        TEXT_FUNCTIONS,
        UTF8PROC_TABLES,
        BLOB_UUID_TEXT,
        REGEX_FUNCTIONS,
        LIST_CONSTANT,
        ASCII_CASE,
        UNSUPPORTED_STRING_OPERATIONS,
        FUNCTION_DESCRIPTOR,
        REWRITE_FUNCTION_SET,
        FUNCTION_OVERLOAD,
        FUNCTION_REGISTRY,
        FUNCTION_LIBRARY,
        BUILT_IN_FUNCTIONS,
        SCALAR_DEFINITION,
        AGGREGATE_DEFINITION,
        PLUGIN_HANDLES,
        FUNCTION_IMPLEMENTATION,
        CAST_RULES,
        NESTED_FIELDS,
        FUNCTION_MISMATCH_EXCEPTION,
        NULL_RULE,
        DETERMINISM,
        SIDE_EFFECT,
        ERROR_BEHAVIOR,
        SCALAR_IMPLEMENTATION,
        VECTOR_CAPABILITY,
        SCALAR_FUNCTIONS,
        INTEGER_SCALARS,
        INTEGER_RANGES,
        FLOATING_TEXT,
        DECIMAL_TEXT,
        EXACT_SCALARS,
        FLOATING_MATH,
        FLOATING_SCALARS,
        DATE_PARSER,
        TIMESTAMP_TEXT,
        INTERVAL_TEXT,
        DATETIME_PATTERN,
        TIMESTAMP_SCALARS,
        FUNCTION_CONVERSION_EXCEPTION,
        KERNEL_DESCRIPTOR,
        KERNEL_METHOD,
        KERNEL_CONSTANT,
        KERNEL_DESCRIPTORS,
        VECTOR_HASH_FUNCTIONS,
        VECTOR_KEY_EQUALITY,
        KEY_HASH,
        KEY_EQUALITY,
        COUNT_INPUTS,
        AGGREGATE_KIND,
        AGGREGATE_FUNCTION,
        AGGREGATE_ENTRIES,
        BYTE_STORE,
        EXACT_AVERAGE,
        AGGREGATE_OVERFLOW_EXCEPTION,
        TABLE_FUNCTIONS,
        UNSUPPORTED_BUILTIN,
        EXTENSION_FUNCTIONS,
        ARBITRARY_USER_FUNCTIONS);
  }
}
