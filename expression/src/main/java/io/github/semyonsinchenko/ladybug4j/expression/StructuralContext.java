package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.NestedFields;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArgumentAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DistanceScratch;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NestedComparator;
import io.github.semyonsinchenko.ladybug4j.function.kernel.PathWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.PatternCache;
import io.github.semyonsinchenko.ladybug4j.function.kernel.RegexCache;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StructWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.UnionWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The worker-local structural state one function evaluator's generated kernel borrows: a {@link
 * ValueAccess} per operand, the {@link ArgumentAccess} of a variable-arity kernel, the output
 * cursor of a list-, struct-, union-, or value-producing kernel, and the nested comparator of a
 * nested comparison, nested element search, or nested map key. Everything is resolved once from the
 * complete operand and result types when the evaluator is created and rebound per batch: the
 * extracted child of {@code STRUCT_EXTRACT} and {@code UNION_EXTRACT} comes from the bound literal
 * key through {@link NestedFields}, and a comparison of two structs or unions whose types differ
 * only in their own names reads the right operand under the left's layout. Generated classes
 * receive the context as an argument and never store it.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), owned and closed by its evaluator. Not
 * thread-safe.
 */
final class StructuralContext implements AutoCloseable {

  /** The context of a kernel without structural operands. */
  static final StructuralContext NONE =
      new StructuralContext(null, null, null, null, null, null, null, null, null, null, null, null);

  final ValueAccess[] accesses;
  final ArgumentAccess arguments;
  final ListWriter lists;
  final ValueWriter values;
  final StructWriter structs;
  final UnionWriter unions;
  final PathWriter paths;
  final NestedComparator comparator;
  final PatternCache patterns;
  final RegexCache regexes;
  final DistanceScratch distances;
  private final MemoryMetrics metrics;

  private StructuralContext(
      ValueAccess[] accesses,
      ArgumentAccess arguments,
      ListWriter lists,
      ValueWriter values,
      StructWriter structs,
      UnionWriter unions,
      PathWriter paths,
      NestedComparator comparator,
      PatternCache patterns,
      RegexCache regexes,
      DistanceScratch distances,
      MemoryMetrics metrics) {
    this.metrics = metrics;
    this.accesses = accesses;
    this.arguments = arguments;
    this.lists = lists;
    this.values = values;
    this.structs = structs;
    this.unions = unions;
    this.paths = paths;
    this.comparator = comparator;
    this.patterns = patterns;
    this.regexes = regexes;
    this.distances = distances;
  }

  /**
   * The context of {@code function} over children of {@code childTypes}, with a result of {@code
   * resultLayout} in vectors of {@code capacity} rows; {@link #NONE} for a non-structural kernel.
   */
  static StructuralContext create(
      ExpressionDescription.Function function,
      List<LogicalType> childTypes,
      VectorLayout resultLayout,
      int capacity,
      MemoryGovernor governor) {
    if (function.kernel().capability() != VectorCapability.STRUCTURAL) {
      return NONE;
    }
    ValueAccess[] accesses = new ValueAccess[childTypes.size()];
    for (int i = 0; i < accesses.length; i++) {
      LogicalType type = childTypes.get(i);
      // An untyped NULL argument is a Boolean-layout literal, as the literal evaluator builds it.
      accesses[i] =
          new ValueAccess(
              type.id() == LogicalTypeId.ANY
                  ? VectorLayout.booleanLayout(true)
                  : NestedVectors.layoutOf(type));
    }
    ScalarImplementation implementation = function.kernel().implementation();
    ArgumentAccess arguments = implementation.isVarLength() ? new ArgumentAccess(accesses) : null;
    if (implementation == ScalarImplementation.STRUCT_EXTRACT
        || implementation == ScalarImplementation.UNION_EXTRACT) {
      LogicalType parent = childTypes.get(0);
      int field = NestedFields.fieldIndex(parent, literalKey(function));
      if (parent.id() == LogicalTypeId.UNION && field == 0) {
        accesses[0].selectTag();
      } else {
        accesses[0].selectChild(NestedFields.childIndex(parent, field));
      }
    } else if (implementation == ScalarImplementation.PATH_NODES) {
      accesses[0].selectChild(0);
    } else if (implementation == ScalarImplementation.PATH_RELS) {
      accesses[0].selectChild(1);
    } else if (implementation == ScalarImplementation.PROPERTIES) {
      LogicalType element = CastRules.elementType(childTypes.get(0));
      accesses[0].selectElementChild(NestedFields.fieldIndex(element, literalKey(function)));
    }
    ListWriter lists = null;
    ValueWriter values = null;
    StructWriter structs = null;
    UnionWriter unions = null;
    PathWriter paths = null;
    NestedComparator comparator = null;
    try {
      if (implementation == ScalarImplementation.PATH_PACK) {
        paths = pathWriter(function.logicalType(), childTypes, resultLayout, governor);
      }
      switch (resultLayout.form()) {
        case LIST, FIXED_LIST ->
            lists =
                implementation == ScalarImplementation.LIST_EXTRACT
                        || copiesElement(implementation)
                        || implementation == ScalarImplementation.STRUCT_EXTRACT
                        || implementation == ScalarImplementation.UNION_EXTRACT
                        || implementation == ScalarImplementation.PATH_NODES
                        || implementation == ScalarImplementation.PATH_RELS
                    ? null
                    : new ListWriter(resultLayout, governor);
        case STRUCT ->
            structs =
                implementation == ScalarImplementation.STRUCT_PACK
                        || implementation == ScalarImplementation.PROPERTIES_PACK
                    ? new StructWriter(resultLayout, governor)
                    : implementation == ScalarImplementation.PATTERN_PACK
                        // A node value's _ID is field 0, a relationship value's field 3.
                        ? new StructWriter(
                            resultLayout,
                            function.logicalType().id() == LogicalTypeId.REL ? 3 : 0,
                            governor)
                        : null;
        case DENSE_UNION ->
            unions =
                implementation == ScalarImplementation.UNION_VALUE
                    ? new UnionWriter(resultLayout, governor)
                    : null;
        case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED -> {}
      }
      if (lists == null && structs == null && unions == null && writesValue(implementation)) {
        values = new ValueWriter(resultLayout, capacity, governor);
      }
      LogicalType compared = comparedType(implementation, childTypes);
      if (compared != null) {
        boolean namesDiffer = isComparison(implementation) && !childTypes.get(1).equals(compared);
        if (namesDiffer) {
          accesses[1].compareAs(NestedVectors.layoutOf(compared));
        }
        comparator = new NestedComparator(KeyShape.of(compared), namesDiffer, governor);
      }
    } catch (RuntimeException | Error failure) {
      if (lists != null) {
        lists.close();
      }
      if (values != null) {
        values.close();
      }
      if (structs != null) {
        structs.close();
      }
      if (unions != null) {
        unions.close();
      }
      if (paths != null) {
        paths.close();
      }
      throw failure;
    }
    return new StructuralContext(
        accesses,
        arguments,
        lists,
        values,
        structs,
        unions,
        paths,
        comparator,
        usesPatterns(implementation) ? new PatternCache() : null,
        implementation.isRegex() ? new RegexCache() : null,
        implementation == ScalarImplementation.LEVENSHTEIN ? new DistanceScratch() : null,
        governor.metrics());
  }

  /**
   * The {@code PATH_PACK} writer: each segment's kind from its type, and its field maps into the
   * path's node and relationship element fields, matched by name as native {@code
   * StructType::getFieldIdx} does.
   */
  private static PathWriter pathWriter(
      LogicalType path, List<LogicalType> segments, VectorLayout layout, MemoryGovernor governor) {
    LogicalType nodeType = CastRules.elementType(CastRules.fields(path).get(0).type());
    LogicalType relType = CastRules.elementType(CastRules.fields(path).get(1).type());
    int[] kinds = new int[segments.size()];
    int[][] nodeMaps = new int[segments.size()][];
    int[][] relMaps = new int[segments.size()][];
    for (int s = 0; s < kinds.length; s++) {
      LogicalType segment = segments.get(s);
      LogicalTypeId id = segment.id();
      if (id == LogicalTypeId.NODE) {
        kinds[s] = PathWriter.NODE;
        nodeMaps[s] = fieldMap(nodeType, segment);
      } else if (id == LogicalTypeId.REL) {
        kinds[s] = PathWriter.REL;
        relMaps[s] = fieldMap(relType, segment);
      } else if (id == LogicalTypeId.RECURSIVE_REL) {
        kinds[s] = PathWriter.RECURSIVE;
        nodeMaps[s] =
            fieldMap(nodeType, CastRules.elementType(CastRules.fields(segment).get(0).type()));
        relMaps[s] =
            fieldMap(relType, CastRules.elementType(CastRules.fields(segment).get(1).type()));
      } else {
        throw new IllegalArgumentException("a path segment is a graph value, not " + segment);
      }
    }
    return new PathWriter(layout, kinds, nodeMaps, relMaps, governor);
  }

  /** The source field of each field of {@code result} in {@code source}, or -1 when absent. */
  private static int[] fieldMap(LogicalType result, LogicalType source) {
    List<LogicalType.StructField> fields = CastRules.fields(result);
    int[] map = new int[fields.size()];
    for (int f = 0; f < map.length; f++) {
      map[f] = NestedFields.fieldIndex(source, fields.get(f).name());
    }
    return map;
  }

  /** Whether the kernel writes one value of any layout per row through a {@link ValueWriter}. */
  private static boolean writesValue(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.LABEL
        || implementation == ScalarImplementation.LIST_EXTRACT
        || copiesElement(implementation)
        || implementation == ScalarImplementation.LIST_TO_STRING
        || implementation == ScalarImplementation.STRUCT_EXTRACT
        || implementation == ScalarImplementation.UNION_EXTRACT
        || implementation == ScalarImplementation.UNION_TAG
        || implementation == ScalarImplementation.LIST_CONTAINS
        || implementation == ScalarImplementation.PATH_NODES
        || implementation == ScalarImplementation.PATH_RELS
        || implementation == ScalarImplementation.DAY_NAME
        || implementation == ScalarImplementation.MONTH_NAME
        || implementation == ScalarImplementation.INTERVAL_TO_TEXT
        || implementation == ScalarImplementation.FORMAT_LOCAL
        || implementation == ScalarImplementation.FORMAT_INSTANT
        || implementation.computesText();
  }

  /** Whether the kernel copies one element of its list operand, of any layout, to its result. */
  private static boolean copiesElement(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.LIST_ANY_VALUE
        || implementation == ScalarImplementation.LIST_MIN
        || implementation == ScalarImplementation.LIST_MAX;
  }

  /** Whether the kernel keeps a compiled datetime pattern or text scratch per evaluator. */
  private static boolean usesPatterns(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.INTERVAL_TO_TEXT
        || implementation == ScalarImplementation.TEXT_TO_INTERVAL
        || implementation == ScalarImplementation.FORMAT_LOCAL
        || implementation == ScalarImplementation.FORMAT_INSTANT
        || implementation == ScalarImplementation.PARSE_DATE_PATTERN
        || implementation == ScalarImplementation.PARSE_INSTANT_PATTERN;
  }

  private static boolean isComparison(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.EQUALS
        || implementation == ScalarImplementation.NOT_EQUALS
        || implementation == ScalarImplementation.LESS_THAN
        || implementation == ScalarImplementation.LESS_THAN_EQUALS
        || implementation == ScalarImplementation.GREATER_THAN
        || implementation == ScalarImplementation.GREATER_THAN_EQUALS;
  }

  /** The bound literal key of an extraction, as its UTF-8 text. */
  private static String literalKey(ExpressionDescription.Function function) {
    if (!(function.children().get(1) instanceof ExpressionDescription.Literal literal)
        || !(literal.value() instanceof Utf8Constant key)) {
      throw new IllegalArgumentException(
          function.kernel().implementation() + " needs a bound STRING literal key");
    }
    return new String(key.copyBytes(), StandardCharsets.UTF_8);
  }

  /**
   * The nested type a kernel compares: both operands of a list comparison, or the element of a
   * search for a nested element; {@code null} when no nested comparison runs.
   */
  private static LogicalType comparedType(
      ScalarImplementation implementation, List<LogicalType> childTypes) {
    return switch (implementation) {
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          childTypes.get(0);
      case LIST_CONTAINS, LIST_POSITION -> {
        LogicalType element = childTypes.get(1);
        yield isNested(element) && element.equals(CastRules.elementType(childTypes.get(0)))
            ? element
            : null;
      }
      case MAP_EXTRACT -> {
        LogicalType key = childTypes.get(1);
        yield isNested(key) ? key : null;
      }
      case LIST_SORT,
          LIST_REVERSE_SORT,
          LIST_DISTINCT,
          LIST_UNIQUE,
          LIST_HAS_ALL,
          LIST_HAS_ANY,
          LIST_MIN,
          LIST_MAX ->
          childTypes.get(0);
      case UNIMPLEMENTED,
          PLUGIN,
          LABEL,
          PATTERN_PACK,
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
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          LIST_ANY_VALUE,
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
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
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
          null;
    };
  }

  private static boolean isNested(LogicalType type) {
    LogicalTypeId id = type.id();
    return id == LogicalTypeId.LIST
        || id == LogicalTypeId.ARRAY
        || id == LogicalTypeId.STRUCT
        || id == LogicalTypeId.MAP
        || id == LogicalTypeId.UNION;
  }

  /** Binds the batch's result vector to the output cursor. */
  void bindOutput(ValueVector result) {
    if (lists != null) {
      lists.bind(result);
    } else if (values != null) {
      values.bind(result);
    } else if (structs != null) {
      structs.bind(result);
    } else if (unions != null) {
      unions.bind(result);
    } else if (paths != null) {
      paths.bind(result);
    }
  }

  /**
   * Completes the batch's output and records the element bytes it copied as {@link
   * CopyReason#RESULT}, once per batch; a failed batch publishes nothing and records nothing.
   */
  void finishOutput() {
    long copied = 0;
    if (lists != null) {
      lists.finish();
      copied = lists.takeCopiedBytes();
    } else if (values != null) {
      values.finish();
      copied = values.takeCopiedBytes();
    } else if (structs != null) {
      structs.finish();
      copied = structs.takeCopiedBytes();
    } else if (unions != null) {
      unions.finish();
      copied = unions.takeCopiedBytes();
    } else if (paths != null) {
      paths.finish();
      copied = paths.takeCopiedBytes();
    }
    if (copied > 0) {
      metrics.recordCopy(CopyReason.RESULT, copied);
    }
  }

  @Override
  public void close() {
    if (lists != null) {
      lists.close();
    }
    if (values != null) {
      values.close();
    }
    if (structs != null) {
      structs.close();
    }
    if (unions != null) {
      unions.close();
    }
    if (paths != null) {
      paths.close();
    }
    if (comparator != null) {
      comparator.close();
    }
  }
}
