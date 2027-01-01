package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DivisorMagic;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The fixed table of every implemented kernel's {@link KernelDescriptor}, built once at class
 * initialization: the six comparisons over {@code BOOL}, {@code INT64}, {@code DATE} ({@code
 * INT32}), {@code STRING}, and {@code INTERNAL_ID}; {@code AND}; {@code OR}; {@code NOT}; {@code
 * IS_NULL}; {@code IS_NOT_NULL}; the {@code INT64} overloads of {@code + - * / %} and {@code
 * NEGATE}; {@code CONTAINS}; string-to-date conversion; and the aggregate inputs of {@code COUNT}
 * and {@code COUNT_STAR}, {@code SUM} and {@code AVG} over {@code INT64}, and {@code MIN} and
 * {@code MAX} over {@code BOOL}, {@code INT64}, {@code DATE} ({@code INT32}), and {@code STRING};
 * then the later kernels, last the casts among {@code DATE} and the timestamp types, whose
 * comparisons, hashes and aggregates are the {@code INT64} kernels.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}); safe to share.
 */
public final class KernelDescriptors {

  /** The physical integer widths with kernels, signed then unsigned. */
  private static final List<PhysicalTypeId> INTEGER_WIDTHS =
      List.of(
          PhysicalTypeId.INT64,
          PhysicalTypeId.INT32,
          PhysicalTypeId.INT16,
          PhysicalTypeId.INT8,
          PhysicalTypeId.UINT64,
          PhysicalTypeId.UINT32,
          PhysicalTypeId.UINT16,
          PhysicalTypeId.UINT8);

  /** The widths added to the original {@code INT64} and {@code INT32} kernels. */
  private static final List<PhysicalTypeId> NARROW_AND_UNSIGNED =
      List.of(
          PhysicalTypeId.INT16,
          PhysicalTypeId.INT8,
          PhysicalTypeId.UINT64,
          PhysicalTypeId.UINT32,
          PhysicalTypeId.UINT16,
          PhysicalTypeId.UINT8);

  /** The widths whose ranges are added next to the original {@code INT64} range. */
  private static final List<PhysicalTypeId> NARROW_AND_UNSIGNED_AND_INT32 =
      List.of(
          PhysicalTypeId.INT32,
          PhysicalTypeId.INT16,
          PhysicalTypeId.INT8,
          PhysicalTypeId.UINT64,
          PhysicalTypeId.UINT32,
          PhysicalTypeId.UINT16,
          PhysicalTypeId.UINT8);

  /** {@code FLOAT} then {@code DOUBLE}. */
  private static final List<PhysicalTypeId> FLOATING =
      List.of(PhysicalTypeId.FLOAT, PhysicalTypeId.DOUBLE);

  /** The decimal physical widths, by precision: up to 4, 9, 18 and 38 digits. */
  private static final List<PhysicalTypeId> DECIMAL_WIDTHS =
      List.of(
          PhysicalTypeId.INT16, PhysicalTypeId.INT32, PhysicalTypeId.INT64, PhysicalTypeId.INT128);

  private static final List<PhysicalTypeId> WIDE =
      List.of(PhysicalTypeId.INT128, PhysicalTypeId.UINT128);

  /** {@code DATE} and the timestamp types, the sources and targets of the temporal casts. */
  private static final List<LogicalTypeId> TEMPORAL =
      List.of(
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  /** The element types of {@code LIST_SUM} and {@code LIST_PRODUCT}. */
  private static final List<PhysicalTypeId> LIST_ARITHMETIC =
      List.of(
          PhysicalTypeId.INT64,
          PhysicalTypeId.INT32,
          PhysicalTypeId.INT16,
          PhysicalTypeId.INT8,
          PhysicalTypeId.UINT64,
          PhysicalTypeId.UINT32,
          PhysicalTypeId.UINT16,
          PhysicalTypeId.UINT8,
          PhysicalTypeId.FLOAT,
          PhysicalTypeId.DOUBLE);

  /** The definition-name suffixes of {@link #LIST_ARITHMETIC}, in its order. */
  private static final List<String> LIST_ARITHMETIC_SUFFIXES =
      List.of(
          "Int64", "Int32", "Int16", "Int8", "UInt64", "UInt32", "UInt16", "UInt8", "Float",
          "Double");

  private static final List<KernelDescriptor> ALL = build();

  private KernelDescriptors() {}

  /** Every descriptor in table order. */
  public static List<KernelDescriptor> all() {
    return ALL;
  }

  /**
   * The descriptor of {@code implementation} over {@code inputTypes}: the exact match, else a
   * descriptor of the same arity whose inputs are all {@link PhysicalTypeId#ANY}.
   */
  public static Optional<KernelDescriptor> lookup(
      ScalarImplementation implementation, List<PhysicalTypeId> types) {
    List<PhysicalTypeId> inputTypes = asKernelTypes(types);
    KernelDescriptor wildcard = null;
    for (KernelDescriptor descriptor : ALL) {
      if (descriptor.implementation() != implementation
          || descriptor.inputTypes().size() != inputTypes.size()) {
        continue;
      }
      if (descriptor.inputTypes().equals(inputTypes)) {
        return Optional.of(descriptor);
      }
      if (wildcard == null && acceptsAll(descriptor.inputTypes(), inputTypes)) {
        wildcard = descriptor;
      }
    }
    return Optional.ofNullable(wildcard);
  }

  /** Whether every input equals its parameter or the parameter is {@link PhysicalTypeId#ANY}. */
  private static boolean acceptsAll(List<PhysicalTypeId> parameters, List<PhysicalTypeId> inputs) {
    for (int i = 0; i < parameters.size(); i++) {
      if (parameters.get(i) != PhysicalTypeId.ANY && parameters.get(i) != inputs.get(i)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The descriptor of an overload's physical parameter types. {@code COUNT} over a node or rel
   * counts its internal ID, as native {@code CountFunction::paramRewriteFunc} rewrites it. A
   * temporal cast's descriptor is chosen by its logical types ({@link #temporalCast}).
   */
  public static Optional<KernelDescriptor> forOverload(FunctionOverload overload) {
    if (overload.scalarImplementation().isTemporalCast()) {
      return temporalCast(overload.parameterTypes().getFirst(), overload.returnType());
    }
    List<PhysicalTypeId> types = new ArrayList<>();
    for (LogicalTypeId parameter : overload.parameterTypes()) {
      boolean countedById =
          overload.scalarImplementation() == ScalarImplementation.COUNT
              && (parameter == LogicalTypeId.NODE || parameter == LogicalTypeId.REL);
      types.add(countedById ? PhysicalTypeId.INTERNAL_ID : kernelPhysical(parameter));
    }
    return lookup(overload.scalarImplementation(), types);
  }

  /** The physical type a kernel reads: native stores and compares {@code JSON} as a string. */
  private static PhysicalTypeId kernelPhysical(LogicalTypeId type) {
    return type.physicalType() == PhysicalTypeId.JSON ? PhysicalTypeId.STRING : type.physicalType();
  }

  /** {@code types} with physical {@code JSON} read as {@code STRING}. */
  private static List<PhysicalTypeId> asKernelTypes(List<PhysicalTypeId> types) {
    if (!types.contains(PhysicalTypeId.JSON)) {
      return types;
    }
    List<PhysicalTypeId> out = new ArrayList<>(types);
    out.replaceAll(type -> type == PhysicalTypeId.JSON ? PhysicalTypeId.STRING : type);
    return out;
  }

  private static List<KernelDescriptor> build() {
    List<KernelDescriptor> table = new ArrayList<>();
    List<ScalarImplementation> comparisons =
        List.of(
            ScalarImplementation.EQUALS,
            ScalarImplementation.NOT_EQUALS,
            ScalarImplementation.LESS_THAN,
            ScalarImplementation.LESS_THAN_EQUALS,
            ScalarImplementation.GREATER_THAN,
            ScalarImplementation.GREATER_THAN_EQUALS);
    List<PhysicalTypeId> comparedTypes =
        List.of(
            PhysicalTypeId.BOOL,
            PhysicalTypeId.INT64,
            PhysicalTypeId.INT32,
            PhysicalTypeId.STRING,
            PhysicalTypeId.INTERNAL_ID);
    for (ScalarImplementation comparison : comparisons) {
      for (PhysicalTypeId type : comparedTypes) {
        boolean string = type == PhysicalTypeId.STRING;
        table.add(
            descriptor(
                comparison,
                comparisonDefinition(comparison, type),
                List.of(type, type),
                PhysicalTypeId.BOOL,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                string ? VectorCapability.BYTE_STRING_KERNEL : VectorCapability.PRIMITIVE_LANES,
                string ? 4 : 1,
                "src/include/function/comparison/comparison_functions.h"));
      }
    }
    table.add(
        descriptor(
            ScalarImplementation.AND,
            new KernelMethod("BooleanDefinitions", "and"),
            List.of(PhysicalTypeId.BOOL, PhysicalTypeId.BOOL),
            PhysicalTypeId.BOOL,
            NullRule.THREE_VALUED_AND,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/include/function/boolean/boolean_functions.h"));
    table.add(
        descriptor(
            ScalarImplementation.OR,
            new KernelMethod("BooleanDefinitions", "or"),
            List.of(PhysicalTypeId.BOOL, PhysicalTypeId.BOOL),
            PhysicalTypeId.BOOL,
            NullRule.THREE_VALUED_OR,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/include/function/boolean/boolean_functions.h"));
    table.add(
        descriptor(
            ScalarImplementation.NOT,
            new KernelMethod("BooleanDefinitions", "not"),
            List.of(PhysicalTypeId.BOOL),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/include/function/boolean/boolean_functions.h"));
    table.add(
        descriptor(
            ScalarImplementation.IS_NOT_NULL,
            new KernelMethod("NullDefinitions", "isNotNull"),
            List.of(PhysicalTypeId.ANY),
            PhysicalTypeId.BOOL,
            NullRule.NEVER_NULL_INPUT_SENSITIVE,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/include/function/null/null_functions.h"));
    table.add(
        descriptor(
            ScalarImplementation.IS_NULL,
            new KernelMethod("NullDefinitions", "isNull"),
            List.of(PhysicalTypeId.ANY),
            PhysicalTypeId.BOOL,
            NullRule.NEVER_NULL_INPUT_SENSITIVE,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/include/function/null/null_functions.h"));
    // Version 2: every value contains the empty needle.
    table.add(
        descriptor(
            ScalarImplementation.CONTAINS,
            new KernelMethod("StringDefinitions", "contains"),
            List.of(PhysicalTypeId.STRING, PhysicalTypeId.STRING),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.BYTE_STRING_KERNEL,
            4,
            2,
            "src/include/function/string/functions/find_function.h"));
    table.add(
        descriptor(
            ScalarImplementation.TO_DATE,
            new KernelMethod("DateDefinitions", "toDate"),
            List.of(PhysicalTypeId.STRING),
            PhysicalTypeId.INT32,
            NullRule.PROPAGATE,
            ErrorBehavior.CONVERSION,
            VectorCapability.SCALAR_ONLY,
            16,
            "src/common/types/date_t.cpp"));
    // The narrower and unsigned integer widths follow the original compared types, so earlier
    // descriptors keep their table positions.
    for (ScalarImplementation comparison : comparisons) {
      for (PhysicalTypeId type : NARROW_AND_UNSIGNED) {
        table.add(
            descriptor(
                comparison,
                comparisonDefinition(comparison, type),
                List.of(type, type),
                PhysicalTypeId.BOOL,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                1,
                "src/include/function/comparison/comparison_functions.h"));
      }
    }
    arithmeticDescriptors(table);
    integerArithmeticDescriptors(table);
    mathDescriptors(table);
    castDescriptors(table);
    listDescriptors(table, comparisons);
    nestedDescriptors(table, comparisons);
    pathDescriptors(table);
    for (PhysicalTypeId type : comparedTypes) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
    }
    for (PhysicalTypeId type :
        List.of(
            PhysicalTypeId.LIST,
            PhysicalTypeId.ARRAY,
            // A STRUCT value counts rows like any other; a UNION's physical type is STRUCT and a
            // MAP's is LIST.
            PhysicalTypeId.STRUCT)) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
    }
    table.add(aggregate(ScalarImplementation.COUNT, List.of(), PhysicalTypeId.INT64, "count_star"));
    for (PhysicalTypeId type : NARROW_AND_UNSIGNED) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
    }
    table.add(
        aggregate(
            ScalarImplementation.SUM, List.of(PhysicalTypeId.INT64), PhysicalTypeId.INT128, "sum"));
    table.add(
        aggregate(
            ScalarImplementation.AVG, List.of(PhysicalTypeId.INT64), PhysicalTypeId.DOUBLE, "avg"));
    for (ScalarImplementation minOrMax :
        List.of(ScalarImplementation.MIN, ScalarImplementation.MAX)) {
      for (PhysicalTypeId type :
          List.of(
              PhysicalTypeId.BOOL,
              PhysicalTypeId.INT64,
              PhysicalTypeId.INT32,
              PhysicalTypeId.STRING)) {
        table.add(aggregate(minOrMax, List.of(type), type, "min_max"));
      }
    }
    // A signed width sums to INT128; an unsigned one's UINT128 sum is not a query type.
    for (PhysicalTypeId type :
        List.of(PhysicalTypeId.INT32, PhysicalTypeId.INT16, PhysicalTypeId.INT8)) {
      table.add(aggregate(ScalarImplementation.SUM, List.of(type), PhysicalTypeId.INT128, "sum"));
    }
    for (PhysicalTypeId type : INTEGER_WIDTHS) {
      if (type != PhysicalTypeId.INT64) {
        table.add(aggregate(ScalarImplementation.AVG, List.of(type), PhysicalTypeId.DOUBLE, "avg"));
      }
    }
    for (ScalarImplementation minOrMax :
        List.of(ScalarImplementation.MIN, ScalarImplementation.MAX)) {
      for (PhysicalTypeId type : NARROW_AND_UNSIGNED) {
        table.add(aggregate(minOrMax, List.of(type), type, "min_max"));
      }
    }
    floatingDescriptors(table, comparisons);
    exactDescriptors(table, comparisons);
    temporalDescriptors(table);
    intervalDescriptors(table, comparisons);
    temporalFunctionDescriptors(table);
    temporalBuilderDescriptors(table);
    temporalTextDescriptors(table);
    table.add(parseTimestampText());
    stringDescriptors(table);
    blobUuidDescriptors(table);
    regexDescriptors(table);
    textCastDescriptors(table);
    return List.copyOf(table);
  }

  /**
   * The casts among {@code DATE} and the timestamp types, after every earlier descriptor: one per
   * pair of different types, the target's cast implementation over the source's physical type and
   * the {@code TimestampDefinitions} definition of the source and target units. {@code TIMESTAMP}
   * and {@code TIMESTAMP_TZ} are both µs, so a cast from either to another unit is one descriptor,
   * and the cast between them is the {@code INT64} identity. Several descriptors of one
   * implementation share their physical input type; {@link #temporalCast} tells them apart by the
   * logical types.
   */
  private static void temporalDescriptors(List<KernelDescriptor> table) {
    for (LogicalTypeId source : TEMPORAL) {
      for (LogicalTypeId target : TEMPORAL) {
        if (source == target) {
          continue;
        }
        KernelDescriptor descriptor =
            descriptor(
                FunctionRegistry.temporalCastImplementation(target),
                temporalDefinition(source, target),
                List.of(source.physicalType()),
                target.physicalType(),
                NullRule.PROPAGATE,
                FunctionRegistry.temporalCastFails(source, target)
                    ? ErrorBehavior.OVERFLOW
                    : ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                1,
                "src/include/function/cast/functions/cast_functions.h");
        if (!table.contains(descriptor)) {
          table.add(descriptor);
        }
      }
    }
  }

  /**
   * The {@code INTERVAL} kernels, after every earlier descriptor: the normalized comparisons and
   * the field-wise, date and timestamp operators over {@code IntervalDefinitions}. The physical
   * inputs tell the overloads of one operator apart: a {@code DATE} operand is {@code INT32}, a
   * {@code TIMESTAMP} is {@code INT64}, and {@code *} and {@code /} take an {@code INT64} factor.
   * The two differences have their own implementations.
   */
  private static void intervalDescriptors(
      List<KernelDescriptor> table, List<ScalarImplementation> comparisons) {
    String comparisonSource = "src/common/types/interval_t.cpp";
    PhysicalTypeId interval = PhysicalTypeId.INTERVAL;
    PhysicalTypeId date = PhysicalTypeId.INT32;
    PhysicalTypeId timestamp = PhysicalTypeId.INT64;
    for (ScalarImplementation comparison : comparisons) {
      table.add(
          descriptor(
              comparison,
              comparisonDefinition(comparison, interval),
              List.of(interval, interval),
              PhysicalTypeId.BOOL,
              NullRule.PROPAGATE,
              ErrorBehavior.NEVER,
              VectorCapability.PRIMITIVE_LANES,
              2,
              comparisonSource));
    }
    table.add(
        intervalOperator(
            ScalarImplementation.ADD,
            "addInterval",
            interval,
            interval,
            interval,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.SUBTRACT,
            "subtractInterval",
            interval,
            interval,
            interval,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.MULTIPLY,
            "multiplyInterval",
            interval,
            PhysicalTypeId.INT64,
            interval,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.MULTIPLY,
            "multiplyInt64Interval",
            PhysicalTypeId.INT64,
            interval,
            interval,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.DIVIDE,
            "divideInterval",
            interval,
            PhysicalTypeId.INT64,
            interval,
            ErrorBehavior.RUNTIME));
    table.add(
        intervalOperator(
            ScalarImplementation.ADD,
            "addDateInterval",
            date,
            interval,
            date,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.ADD,
            "addIntervalDate",
            interval,
            date,
            date,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.SUBTRACT,
            "subtractDateInterval",
            date,
            interval,
            date,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.ADD,
            "addTimestampInterval",
            timestamp,
            interval,
            timestamp,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.ADD,
            "addIntervalTimestamp",
            interval,
            timestamp,
            timestamp,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.SUBTRACT,
            "subtractTimestampInterval",
            timestamp,
            interval,
            timestamp,
            ErrorBehavior.OVERFLOW));
    table.add(
        intervalOperator(
            ScalarImplementation.DATE_DIFF,
            "subtractDates",
            date,
            date,
            PhysicalTypeId.INT64,
            ErrorBehavior.NEVER));
    table.add(
        intervalOperator(
            ScalarImplementation.TIMESTAMP_DIFF,
            "subtractTimestamps",
            timestamp,
            timestamp,
            interval,
            ErrorBehavior.NEVER));
    // The aggregate states: COUNT, and MIN and MAX with the normalized order.
    table.add(
        aggregate(ScalarImplementation.COUNT, List.of(interval), PhysicalTypeId.INT64, "count"));
    table.add(aggregate(ScalarImplementation.MIN, List.of(interval), interval, "min_max"));
    table.add(aggregate(ScalarImplementation.MAX, List.of(interval), interval, "min_max"));
    // An exact (list, INTERVAL) kernel, so an interval element never reaches the (list, ANY)
    // position kernel, which reports "not found".
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_CONTAINS,
            "contains" + elementSuffix(interval),
            List.of(PhysicalTypeId.LIST, interval),
            PhysicalTypeId.BOOL,
            READS_ELEMENTS,
            "src/function/list/list_contains_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_POSITION,
            "position" + elementSuffix(interval),
            List.of(PhysicalTypeId.LIST, interval),
            PhysicalTypeId.INT64,
            READS_ELEMENTS,
            "src/include/function/list/functions/list_position_function.h"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.MAP_EXTRACT,
            "mapExtract" + elementSuffix(interval),
            List.of(PhysicalTypeId.LIST, interval),
            PhysicalTypeId.LIST,
            READS_MAP,
            "src/include/function/map/functions/map_extract_function.h"));
  }

  /** The fixed-width temporal functions and {@code DATE} with {@code INT64} days. */
  private static void temporalFunctionDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId i32 = PhysicalTypeId.INT32;
    PhysicalTypeId i64 = PhysicalTypeId.INT64;
    PhysicalTypeId interval = PhysicalTypeId.INTERVAL;
    ErrorBehavior never = ErrorBehavior.NEVER;
    ErrorBehavior overflow = ErrorBehavior.OVERFLOW;
    ErrorBehavior runtime = ErrorBehavior.RUNTIME;
    table.add(temporal(ScalarImplementation.ADD, "addDateDays", List.of(i32, i64), i32, overflow));
    table.add(temporal(ScalarImplementation.ADD, "addDaysDate", List.of(i64, i32), i32, overflow));
    table.add(
        temporal(
            ScalarImplementation.SUBTRACT, "subtractDateDays", List.of(i32, i64), i32, overflow));
    table.add(
        temporal(ScalarImplementation.TEMPORAL_PART, "datePart", List.of(i32, i32), i32, never));
    table.add(
        temporal(
            ScalarImplementation.TEMPORAL_PART, "timestampPart", List.of(i32, i64), i32, never));
    table.add(
        temporal(
            ScalarImplementation.TEMPORAL_SECOND_PART,
            "timestampSeconds",
            List.of(i64),
            i32,
            never));
    table.add(
        temporal(
            ScalarImplementation.INTERVAL_PART,
            "intervalPart",
            List.of(i32, interval),
            i32,
            overflow));
    table.add(
        temporal(
            ScalarImplementation.INTERVAL_SECOND_PART,
            "intervalSeconds",
            List.of(interval),
            i32,
            never));
    table.add(
        temporal(
            ScalarImplementation.TEMPORAL_TRUNC, "truncateDate", List.of(i32, i32), i32, overflow));
    table.add(
        temporal(
            ScalarImplementation.TEMPORAL_TRUNC,
            "truncateTimestamp",
            List.of(i32, i64),
            i64,
            overflow));
    table.add(
        temporal(ScalarImplementation.LAST_DAY, "lastDayOfDate", List.of(i32), i32, overflow));
    table.add(
        temporal(ScalarImplementation.LAST_DAY, "lastDayOfTimestamp", List.of(i64), i32, overflow));
    table.add(
        temporal(ScalarImplementation.MAKE_DATE, "makeDate", List.of(i64, i64, i64), i32, runtime));
    table.add(
        temporal(ScalarImplementation.FROM_EPOCH, "fromEpoch", List.of(i32, i64), i64, overflow));
    table.add(temporal(ScalarImplementation.TO_EPOCH, "toEpoch", List.of(i32, i64), i64, never));
    table.add(temporal(ScalarImplementation.UNIX_DATE, "dateToEpochDay", List.of(i32), i64, never));
    table.add(
        temporal(
            ScalarImplementation.DATE_FROM_UNIX_DATE,
            "dateFromEpochDay",
            List.of(i64),
            i32,
            overflow));
  }

  private static void temporalBuilderDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId i32 = PhysicalTypeId.INT32;
    PhysicalTypeId i64 = PhysicalTypeId.INT64;
    PhysicalTypeId interval = PhysicalTypeId.INTERVAL;
    ErrorBehavior overflow = ErrorBehavior.OVERFLOW;
    table.add(
        temporal(
            ScalarImplementation.INTERVAL_OF, "intervalOf", List.of(i32, i64), interval, overflow));
    table.add(
        temporal(
            ScalarImplementation.TIME_BUCKET, "timeBucket", List.of(interval, i64), i64, overflow));
    table.add(
        temporal(
            ScalarImplementation.TIME_BUCKET,
            "timeBucketDate",
            List.of(interval, i32),
            i32,
            overflow));
    table.add(
        temporal(
            ScalarImplementation.INSTANT_TRUNC,
            "truncateInstant",
            List.of(i32, i64, i64),
            i64,
            overflow));
    table.add(
        temporal(
            ScalarImplementation.IS_NOT_FINITE,
            "isNotFinite",
            List.of(PhysicalTypeId.DOUBLE),
            PhysicalTypeId.BOOL,
            ErrorBehavior.NEVER));
    table.add(
        temporal(
            ScalarImplementation.FROM_EPOCH_SECONDS,
            "fromEpochSeconds",
            List.of(PhysicalTypeId.DOUBLE),
            i64,
            ErrorBehavior.RUNTIME));
    table.add(
        temporal(
            ScalarImplementation.MONTHS_BETWEEN,
            "monthsBetween",
            List.of(i64, i64, PhysicalTypeId.BOOL),
            PhysicalTypeId.DOUBLE,
            ErrorBehavior.NEVER));
    table.add(
        temporal(
            ScalarImplementation.MAKE_TIMESTAMP,
            "makeTimestamp",
            List.of(i64, i64, i64, i64, i64, PhysicalTypeId.DOUBLE, i64),
            i64,
            ErrorBehavior.RUNTIME));
    table.add(
        temporal(
            ScalarImplementation.NEXT_DAY,
            "nextDay",
            List.of(PhysicalTypeId.INT32, PhysicalTypeId.STRING),
            PhysicalTypeId.INT32,
            ErrorBehavior.RUNTIME));
    table.add(
        temporal(
            ScalarImplementation.ZONE_HANDLE,
            "zoneHandle",
            List.of(PhysicalTypeId.STRING),
            i64,
            ErrorBehavior.RUNTIME));
    table.add(
        temporal(
            ScalarImplementation.INSTANT_TO_LOCAL,
            "instantToLocal",
            List.of(i64, i64),
            i64,
            overflow));
    table.add(
        temporal(
            ScalarImplementation.LOCAL_TO_INSTANT,
            "localToInstant",
            List.of(i64, i64),
            i64,
            overflow));
    table.add(
        temporal(
            ScalarImplementation.INSTANT_ADD_INTERVAL,
            "instantAddInterval",
            List.of(i64, i64, interval),
            i64,
            overflow));
    table.add(
        temporal(
            ScalarImplementation.INSTANT_SUBTRACT_INTERVAL,
            "instantSubtractInterval",
            List.of(i64, i64, interval),
            i64,
            overflow));
  }

  /** The temporal text kernels: a computed string or a compiled pattern, never fused. */
  private static void temporalTextDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId i32 = PhysicalTypeId.INT32;
    PhysicalTypeId i64 = PhysicalTypeId.INT64;
    PhysicalTypeId text = PhysicalTypeId.STRING;
    PhysicalTypeId interval = PhysicalTypeId.INTERVAL;
    ErrorBehavior never = ErrorBehavior.NEVER;
    ErrorBehavior runtime = ErrorBehavior.RUNTIME;
    String computed = "computes a string, and the fused stage ABI has no string output";
    String compiled = "uses a compiled pattern, and the fused stage ABI has no borrowed state";
    table.add(
        temporalText(
            ScalarImplementation.DAY_NAME, "dayNameDate", List.of(i32), text, never, computed));
    table.add(
        temporalText(
            ScalarImplementation.DAY_NAME,
            "dayNameTimestamp",
            List.of(i64),
            text,
            never,
            computed));
    table.add(
        temporalText(
            ScalarImplementation.MONTH_NAME, "monthNameDate", List.of(i32), text, never, computed));
    table.add(
        temporalText(
            ScalarImplementation.MONTH_NAME,
            "monthNameTimestamp",
            List.of(i64),
            text,
            never,
            computed));
    table.add(
        temporalText(
            ScalarImplementation.INTERVAL_TO_TEXT,
            "intervalToText",
            List.of(interval),
            text,
            never,
            computed));
    table.add(
        temporalText(
            ScalarImplementation.TEXT_TO_INTERVAL,
            "textToInterval",
            List.of(text),
            interval,
            runtime,
            compiled));
    table.add(
        temporalText(
            ScalarImplementation.FORMAT_LOCAL,
            "formatLocal",
            List.of(i64, i64, text),
            text,
            runtime,
            computed));
    table.add(
        temporalText(
            ScalarImplementation.FORMAT_INSTANT,
            "formatInstant",
            List.of(i64, i64, text),
            text,
            runtime,
            computed));
    table.add(
        temporalText(
            ScalarImplementation.PARSE_DATE_PATTERN,
            "parseDatePattern",
            List.of(text, text, i64),
            i32,
            runtime,
            compiled));
    table.add(
        temporalText(
            ScalarImplementation.PARSE_INSTANT_PATTERN,
            "parseInstantPattern",
            List.of(text, text, i64),
            i64,
            runtime,
            compiled));
    table.add(
        temporal(
            ScalarImplementation.PARSE_DATE_DEFAULT,
            "parseDateDefault",
            List.of(text),
            i32,
            runtime));
    table.add(
        temporal(
            ScalarImplementation.PARSE_INSTANT_DEFAULT,
            "parseInstantDefault",
            List.of(text, i64),
            i64,
            runtime));
  }

  /** The string functions: computed strings, never fused. */
  private static void stringDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId text = PhysicalTypeId.STRING;
    PhysicalTypeId i64 = PhysicalTypeId.INT64;
    String computed = "computes a string, and the fused stage ABI has no string output";
    table.add(
        descriptor(
            ScalarImplementation.STARTS_WITH,
            new KernelMethod("StringDefinitions", "startsWith"),
            List.of(text, text),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.BYTE_STRING_KERNEL,
            4,
            "src/function/vector_string_functions.cpp"));
    table.add(
        descriptor(
            ScalarImplementation.ENDS_WITH,
            new KernelMethod("StringDefinitions", "endsWith"),
            List.of(text, text),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.BYTE_STRING_KERNEL,
            4,
            "src/include/function/string/functions/ends_with_function.h"));
    table.add(
        stringText(
            ScalarImplementation.LOWER, "lower", List.of(text), ErrorBehavior.RUNTIME, computed));
    table.add(
        stringText(
            ScalarImplementation.UPPER, "upper", List.of(text), ErrorBehavior.RUNTIME, computed));
    table.add(
        stringText(
            ScalarImplementation.INITCAP,
            "initCap",
            List.of(text),
            ErrorBehavior.RUNTIME,
            computed));
    table.add(
        stringText(
            ScalarImplementation.TRIM, "trim", List.of(text), ErrorBehavior.NEVER, computed));
    table.add(
        stringText(
            ScalarImplementation.LTRIM, "ltrim", List.of(text), ErrorBehavior.NEVER, computed));
    table.add(
        stringText(
            ScalarImplementation.RTRIM, "rtrim", List.of(text), ErrorBehavior.NEVER, computed));
    table.add(
        stringText(
            ScalarImplementation.REPEAT,
            "repeat",
            List.of(text, i64),
            ErrorBehavior.RUNTIME,
            computed));
    table.add(
        stringText(
            ScalarImplementation.REPLACE,
            "replace",
            List.of(text, text, text),
            ErrorBehavior.NEVER,
            computed));
    table.add(
        stringText(
            ScalarImplementation.LPAD,
            "lpad",
            List.of(text, i64, text),
            ErrorBehavior.RUNTIME,
            computed));
    table.add(
        stringText(
            ScalarImplementation.RPAD,
            "rpad",
            List.of(text, i64, text),
            ErrorBehavior.RUNTIME,
            computed));
    table.add(
        stringText(
            ScalarImplementation.SUBSTRING,
            "substring",
            List.of(text, i64, i64),
            ErrorBehavior.NEVER,
            computed));
    table.add(
        stringText(
            ScalarImplementation.LEFT, "left", List.of(text, i64), ErrorBehavior.NEVER, computed));
    table.add(
        stringText(
            ScalarImplementation.RIGHT,
            "right",
            List.of(text, i64),
            ErrorBehavior.NEVER,
            computed));
    table.add(
        stringText(
            ScalarImplementation.REVERSE, "reverse", List.of(text), ErrorBehavior.NEVER, computed));
    table.add(
        stringText(
            ScalarImplementation.STRING_EXTRACT,
            "extract",
            List.of(text, i64),
            ErrorBehavior.NEVER,
            computed));
    table.add(
        stringText(
            ScalarImplementation.STRING_LIST_EXTRACT,
            "listExtract",
            List.of(text, i64),
            ErrorBehavior.NEVER,
            computed));
    table.add(
        new KernelDescriptor(
            ScalarImplementation.STRING_SIZE,
            new KernelMethod("StringDefinitions", "size"),
            List.of(text),
            i64,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            VectorCapability.STRUCTURAL,
            16,
            // Version 2: a CR LF pair is one cluster on the ASCII path too.
            2,
            FunctionOverload.CODEGEN_ABI_VERSION,
            "segments grapheme clusters through the utf8proc tables; no fused-stage measurement",
            "src/include/function/list/functions/list_len_function.h",
            List.of()));
    table.add(
        stringText(
            ScalarImplementation.SPLIT_PART,
            "splitPart",
            List.of(text, text, i64),
            ErrorBehavior.NEVER,
            computed));
    // The variable-arity concatenations, the list-output split, and the distance.
    table.add(
        string(
            ScalarImplementation.CONCAT,
            "concat",
            List.of(PhysicalTypeId.ANY),
            text,
            NullRule.NEVER_NULL,
            "takes any number of arguments, and the fused stage ABI has no string output"));
    table.add(
        string(
            ScalarImplementation.CONCAT_WS,
            "concatWs",
            List.of(PhysicalTypeId.ANY),
            text,
            NullRule.NEVER_NULL,
            "takes any number of arguments, and the fused stage ABI has no string output"));
    table.add(
        string(
            ScalarImplementation.STRING_SPLIT,
            "stringSplit",
            List.of(text, text),
            PhysicalTypeId.LIST,
            NullRule.PROPAGATE,
            "produces a variable-length list, and the fused stage ABI has no child-domain output"
                + " cursor"));
    table.add(
        string(
            ScalarImplementation.LEVENSHTEIN,
            "levenshtein",
            List.of(text, text),
            i64,
            NullRule.PROPAGATE,
            "uses per-evaluator row scratch, and the fused stage ABI has no borrowed state"));
  }

  private static KernelDescriptor string(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      NullRule nullRule,
      String unfusableReason) {
    return new KernelDescriptor(
        implementation,
        new KernelMethod("StringDefinitions", method),
        inputs,
        output,
        nullRule,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        VectorCapability.STRUCTURAL,
        16,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        "src/function/vector_string_functions.cpp",
        List.of());
  }

  /** The casts and functions of {@code BLOB}, {@code UUID} and {@code JSON}. */
  private static void blobUuidDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId text = PhysicalTypeId.STRING;
    PhysicalTypeId wide = PhysicalTypeId.INT128;
    String computed = "computes a string, and the fused stage ABI has no string output";
    String parsed = "parses text into a 16-byte value; no fused-stage measurement";
    table.add(
        blobUuid(
            ScalarImplementation.BLOB_TO_TEXT,
            "blobToText",
            List.of(text),
            text,
            ErrorBehavior.NEVER,
            computed));
    table.add(
        blobUuid(
            ScalarImplementation.TEXT_TO_BLOB,
            "textToBlob",
            List.of(text),
            text,
            ErrorBehavior.RUNTIME,
            computed));
    table.add(
        blobUuid(
            ScalarImplementation.UUID_TO_TEXT,
            "uuidToText",
            List.of(wide),
            text,
            ErrorBehavior.NEVER,
            computed));
    table.add(
        blobUuid(
            ScalarImplementation.TEXT_TO_UUID,
            "textToUuid",
            List.of(text),
            wide,
            ErrorBehavior.RUNTIME,
            parsed));
    table.add(
        blobUuid(
            ScalarImplementation.COPY_TEXT,
            "copyText",
            List.of(text),
            text,
            ErrorBehavior.NEVER,
            computed));
    table.add(
        blobUuid(
            ScalarImplementation.OCTET_LENGTH,
            "octetLength",
            List.of(text),
            PhysicalTypeId.INT64,
            ErrorBehavior.NEVER,
            "reads only the byte length; no fused-stage measurement"));
    table.add(
        blobUuid(
            ScalarImplementation.DECODE,
            "decode",
            List.of(text),
            text,
            ErrorBehavior.RUNTIME,
            computed));
    String[] integerMethods = {
      "int8ToText", "int16ToText", "int32ToText", "int64ToText",
      "uint8ToText", "uint16ToText", "uint32ToText", "uint64ToText"
    };
    PhysicalTypeId[] integerTypes = {
      PhysicalTypeId.INT8, PhysicalTypeId.INT16, PhysicalTypeId.INT32, PhysicalTypeId.INT64,
      PhysicalTypeId.UINT8, PhysicalTypeId.UINT16, PhysicalTypeId.UINT32, PhysicalTypeId.UINT64
    };
    for (int i = 0; i < integerTypes.length; i++) {
      table.add(
          blobUuid(
              ScalarImplementation.CAST_TO_STRING,
              integerMethods[i],
              List.of(integerTypes[i]),
              text,
              ErrorBehavior.NEVER,
              computed));
    }
  }

  /**
   * Native's casts from {@code STRING} to every numeric type and {@code BOOL}, as {@code STRING}
   * kernels of the target's cast implementation (fused like {@code TO_DATE}), and the casts of the
   * remaining scalar types to {@code STRING} (unfused: the fused stage ABI has no string output),
   * over {@code TextCastDefinitions}.
   */
  private static void textCastDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId text = PhysicalTypeId.STRING;
    String source = "src/include/function/cast/functions/cast_string_non_nested_functions.h";
    record Target(ScalarImplementation implementation, String suffix, PhysicalTypeId type) {}
    List<Target> targets =
        List.of(
            new Target(ScalarImplementation.CAST_TO_INT8, "Int8", PhysicalTypeId.INT8),
            new Target(ScalarImplementation.CAST_TO_INT16, "Int16", PhysicalTypeId.INT16),
            new Target(ScalarImplementation.CAST_TO_INT32, "Int32", PhysicalTypeId.INT32),
            new Target(ScalarImplementation.CAST_TO_INT64, "Int64", PhysicalTypeId.INT64),
            new Target(ScalarImplementation.CAST_TO_UINT8, "UInt8", PhysicalTypeId.UINT8),
            new Target(ScalarImplementation.CAST_TO_UINT16, "UInt16", PhysicalTypeId.UINT16),
            new Target(ScalarImplementation.CAST_TO_UINT32, "UInt32", PhysicalTypeId.UINT32),
            new Target(ScalarImplementation.CAST_TO_UINT64, "UInt64", PhysicalTypeId.UINT64),
            new Target(ScalarImplementation.CAST_TO_INT128, "Int128", PhysicalTypeId.INT128),
            new Target(ScalarImplementation.CAST_TO_UINT128, "UInt128", PhysicalTypeId.UINT128),
            new Target(ScalarImplementation.CAST_TO_DOUBLE, "Double", PhysicalTypeId.DOUBLE),
            new Target(ScalarImplementation.CAST_TO_FLOAT, "Float", PhysicalTypeId.FLOAT),
            new Target(ScalarImplementation.CAST_TO_BOOL, "Bool", PhysicalTypeId.BOOL));
    for (Target target : targets) {
      table.add(
          textCast(
              target.implementation(),
              "castStringTo" + target.suffix(),
              List.of(text),
              target.type(),
              ErrorBehavior.CONVERSION,
              VectorCapability.SCALAR_ONLY,
              "",
              source,
              List.of()));
    }
    for (PhysicalTypeId width : DECIMAL_WIDTHS) {
      List<KernelConstant> constants = new ArrayList<>(factor(width == PhysicalTypeId.INT128));
      constants.addAll(bound(width));
      table.add(
          textCast(
              ScalarImplementation.CAST_TO_DECIMAL,
              "castStringTo" + decimalSuffix(width),
              List.of(text),
              width,
              ErrorBehavior.CONVERSION,
              VectorCapability.SCALAR_ONLY,
              "",
              source,
              constants));
    }
    String computed = "computes a string, and the fused stage ABI has no string output";
    String rendering = "src/include/common/type_utils.h";
    record Rendered(ScalarImplementation implementation, String method, PhysicalTypeId type) {}
    List<Rendered> rendered =
        List.of(
            new Rendered(ScalarImplementation.CAST_TO_STRING, "boolToText", PhysicalTypeId.BOOL),
            new Rendered(ScalarImplementation.CAST_TO_STRING, "floatToText", PhysicalTypeId.FLOAT),
            new Rendered(
                ScalarImplementation.CAST_TO_STRING, "doubleToText", PhysicalTypeId.DOUBLE),
            new Rendered(
                ScalarImplementation.CAST_TO_STRING, "int128ToText", PhysicalTypeId.INT128),
            new Rendered(
                ScalarImplementation.CAST_TO_STRING, "uint128ToText", PhysicalTypeId.UINT128),
            new Rendered(ScalarImplementation.DATE_TO_TEXT, "dateToText", PhysicalTypeId.INT32),
            new Rendered(
                ScalarImplementation.TIMESTAMP_TO_TEXT, "timestampToText", PhysicalTypeId.INT64),
            new Rendered(
                ScalarImplementation.TIMESTAMP_TZ_TO_TEXT,
                "timestampTzToText",
                PhysicalTypeId.INT64),
            new Rendered(
                ScalarImplementation.TIMESTAMP_NS_TO_TEXT,
                "timestampNsToText",
                PhysicalTypeId.INT64),
            new Rendered(
                ScalarImplementation.TIMESTAMP_MS_TO_TEXT,
                "timestampMsToText",
                PhysicalTypeId.INT64),
            new Rendered(
                ScalarImplementation.TIMESTAMP_SEC_TO_TEXT,
                "timestampSecToText",
                PhysicalTypeId.INT64));
    for (Rendered value : rendered) {
      table.add(
          textCast(
              value.implementation(),
              value.method(),
              List.of(value.type()),
              text,
              ErrorBehavior.NEVER,
              VectorCapability.STRUCTURAL,
              computed,
              rendering,
              List.of()));
    }
    for (PhysicalTypeId width : DECIMAL_WIDTHS) {
      table.add(
          textCast(
              ScalarImplementation.DECIMAL_TO_TEXT,
              decimalSuffix(width).toLowerCase(java.util.Locale.ROOT) + "ToText",
              List.of(width),
              text,
              ErrorBehavior.NEVER,
              VectorCapability.STRUCTURAL,
              computed,
              "src/include/function/cast/functions/cast_decimal.h",
              List.of(KernelConstant.SOURCE_SCALE)));
    }
  }

  private static KernelDescriptor textCast(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      ErrorBehavior errorBehavior,
      VectorCapability capability,
      String unfusableReason,
      String nativeSource,
      List<KernelConstant> constants) {
    return new KernelDescriptor(
        implementation,
        new KernelMethod("TextCastDefinitions", method),
        inputs,
        output,
        NullRule.PROPAGATE,
        errorBehavior,
        SideEffect.NONE,
        capability,
        16,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        nativeSource,
        constants);
  }

  /** The regex functions, over SafeRE. */
  private static void regexDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId text = PhysicalTypeId.STRING;
    PhysicalTypeId i64 = PhysicalTypeId.INT64;
    PhysicalTypeId list = PhysicalTypeId.LIST;
    ErrorBehavior never = ErrorBehavior.NEVER;
    ErrorBehavior runtime = ErrorBehavior.RUNTIME;
    String compiled = "uses a compiled pattern, and the fused stage ABI has no borrowed state";
    String full = "src/function/string/regex_full_match_function.cpp";
    String replace = "src/function/string/regex_replace_function.cpp";
    String functions = "src/function/vector_string_functions.cpp";
    table.add(
        regex(
            ScalarImplementation.REGEXP_FULL_MATCH,
            "fullMatch",
            List.of(text, text),
            PhysicalTypeId.BOOL,
            never,
            compiled,
            full));
    table.add(
        regex(
            ScalarImplementation.REGEXP_MATCHES,
            "matches",
            List.of(text, text),
            PhysicalTypeId.BOOL,
            never,
            compiled,
            functions));
    table.add(
        regex(
            ScalarImplementation.REGEXP_REPLACE,
            "replace",
            List.of(text, text, text),
            text,
            never,
            compiled,
            replace));
    table.add(
        regex(
            ScalarImplementation.REGEXP_REPLACE,
            "replaceGlobal",
            List.of(text, text, text, text),
            text,
            never,
            compiled,
            replace));
    table.add(
        regex(
            ScalarImplementation.REGEXP_EXTRACT,
            "extract",
            List.of(text, text),
            text,
            runtime,
            compiled,
            functions));
    table.add(
        regex(
            ScalarImplementation.REGEXP_EXTRACT,
            "extractGroup",
            List.of(text, text, i64),
            text,
            runtime,
            compiled,
            functions));
    table.add(
        regex(
            ScalarImplementation.REGEXP_EXTRACT_ALL,
            "extractAll",
            List.of(text, text),
            list,
            runtime,
            compiled,
            functions));
    table.add(
        regex(
            ScalarImplementation.REGEXP_EXTRACT_ALL,
            "extractAllGroup",
            List.of(text, text, i64),
            list,
            runtime,
            compiled,
            functions));
    table.add(
        regex(
            ScalarImplementation.REGEXP_SPLIT_TO_ARRAY,
            "splitToArray",
            List.of(text, text),
            list,
            never,
            compiled,
            functions));
  }

  /** A regex kernel. Version 2: a pattern compiles as given, with no second unescape. */
  private static KernelDescriptor regex(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      ErrorBehavior errorBehavior,
      String unfusableReason,
      String nativeSource) {
    return new KernelDescriptor(
        implementation,
        new KernelMethod("RegexDefinitions", method),
        inputs,
        output,
        NullRule.PROPAGATE,
        errorBehavior,
        SideEffect.NONE,
        VectorCapability.STRUCTURAL,
        64,
        2,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        nativeSource,
        List.of());
  }

  private static KernelDescriptor blobUuid(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      ErrorBehavior errorBehavior,
      String unfusableReason) {
    return new KernelDescriptor(
        implementation,
        new KernelMethod("BlobUuidDefinitions", method),
        inputs,
        output,
        NullRule.PROPAGATE,
        errorBehavior,
        SideEffect.NONE,
        VectorCapability.STRUCTURAL,
        16,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        "src/function/cast/vector_cast_functions.cpp",
        List.of());
  }

  /**
   * A string-producing text kernel. Version 2 of the grapheme kernels: one character unit, a CR LF
   * pair being one cluster on every path, and no clamping in extraction.
   */
  private static KernelDescriptor stringText(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      ErrorBehavior errorBehavior,
      String unfusableReason) {
    boolean grapheme =
        implementation == ScalarImplementation.SUBSTRING
            || implementation == ScalarImplementation.LEFT
            || implementation == ScalarImplementation.RIGHT
            || implementation == ScalarImplementation.REVERSE
            || implementation == ScalarImplementation.STRING_EXTRACT
            || implementation == ScalarImplementation.STRING_LIST_EXTRACT;
    return new KernelDescriptor(
        implementation,
        new KernelMethod("StringDefinitions", method),
        inputs,
        PhysicalTypeId.STRING,
        NullRule.PROPAGATE,
        errorBehavior,
        SideEffect.NONE,
        VectorCapability.STRUCTURAL,
        16,
        grapheme ? 2 : 1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        "src/function/vector_string_functions.cpp",
        List.of());
  }

  private static KernelDescriptor parseTimestampText() {
    return temporal(
        ScalarImplementation.PARSE_TIMESTAMP_TEXT,
        "parseTimestampText",
        List.of(PhysicalTypeId.STRING),
        PhysicalTypeId.INT64,
        ErrorBehavior.RUNTIME);
  }

  private static KernelDescriptor temporalText(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      ErrorBehavior errorBehavior,
      String unfusableReason) {
    return new KernelDescriptor(
        implementation,
        new KernelMethod("TemporalDefinitions", method),
        inputs,
        output,
        NullRule.PROPAGATE,
        errorBehavior,
        SideEffect.NONE,
        VectorCapability.STRUCTURAL,
        32,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        "src/function/vector_date_functions.cpp",
        List.of());
  }

  private static KernelDescriptor temporal(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      ErrorBehavior errorBehavior) {
    return descriptor(
        implementation,
        new KernelMethod("TemporalDefinitions", method),
        inputs,
        output,
        NullRule.PROPAGATE,
        errorBehavior,
        VectorCapability.PRIMITIVE_LANES,
        4,
        "src/function/vector_date_functions.cpp");
  }

  private static KernelDescriptor intervalOperator(
      ScalarImplementation implementation,
      String method,
      PhysicalTypeId left,
      PhysicalTypeId right,
      PhysicalTypeId output,
      ErrorBehavior errorBehavior) {
    return descriptor(
        implementation,
        new KernelMethod("IntervalDefinitions", method),
        List.of(left, right),
        output,
        NullRule.PROPAGATE,
        errorBehavior,
        VectorCapability.PRIMITIVE_LANES,
        method.startsWith("divide") ? 16 : 4,
        "src/common/types/interval_t.cpp");
  }

  /** The definition of the cast from {@code source} to {@code target}, both temporal types. */
  private static KernelMethod temporalDefinition(LogicalTypeId source, LogicalTypeId target) {
    String from = temporalUnit(source);
    String to = temporalUnit(target);
    if (from.equals(to)) {
      return new KernelMethod("CastDefinitions", "castInt64ToInt64");
    }
    return new KernelMethod("TimestampDefinitions", "cast" + from + "To" + to);
  }

  /** The unit name of a temporal type in the {@code TimestampDefinitions} names. */
  private static String temporalUnit(LogicalTypeId type) {
    if (type == LogicalTypeId.DATE) {
      return "Date";
    }
    if (type == LogicalTypeId.TIMESTAMP || type == LogicalTypeId.TIMESTAMP_TZ) {
      return "Micros";
    }
    if (type == LogicalTypeId.TIMESTAMP_SEC) {
      return "Seconds";
    }
    if (type == LogicalTypeId.TIMESTAMP_MS) {
      return "Millis";
    }
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      return "Nanos";
    }
    throw new IllegalArgumentException(type + " is not a temporal type");
  }

  /**
   * The kernel of the cast from {@code source} to {@code target} among {@code DATE} and the
   * timestamp types, chosen by the logical types because every timestamp is physical {@code INT64};
   * empty for a same-type pair or a non-temporal type.
   */
  public static Optional<KernelDescriptor> temporalCast(
      LogicalTypeId source, LogicalTypeId target) {
    if (source == target || !TEMPORAL.contains(source) || !TEMPORAL.contains(target)) {
      return Optional.empty();
    }
    ScalarImplementation implementation = FunctionRegistry.temporalCastImplementation(target);
    KernelMethod definition = temporalDefinition(source, target);
    for (KernelDescriptor descriptor : ALL) {
      if (descriptor.implementation() == implementation
          && descriptor.definition().equals(definition)
          && descriptor.inputTypes().equals(List.of(source.physicalType()))) {
        return Optional.of(descriptor);
      }
    }
    return Optional.empty();
  }

  /**
   * The {@code INT128}, {@code UINT128} and decimal kernels, after every earlier descriptor: the
   * 128-bit comparisons, checked arithmetic and casts over {@link Int128Definitions}, the decimal
   * kernels over {@code DecimalDefinitions}, and the 128-bit aggregate inputs. A decimal's
   * comparison, {@code %} and negation are the kernels of its physical integer type, so they have
   * no descriptor of their own.
   */
  private static void exactDescriptors(
      List<KernelDescriptor> table, List<ScalarImplementation> comparisons) {
    String int128Source = "src/common/types/int128_t.cpp";
    for (ScalarImplementation comparison : comparisons) {
      for (PhysicalTypeId type : WIDE) {
        table.add(
            descriptor(
                comparison,
                comparisonDefinition(comparison, type),
                List.of(type, type),
                PhysicalTypeId.BOOL,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                2,
                "src/include/function/comparison/comparison_functions.h"));
      }
    }
    record Arithmetic(ScalarImplementation implementation, String method) {}
    for (PhysicalTypeId type : WIDE) {
      String suffix = wideSuffix(type);
      for (Arithmetic arithmetic :
          List.of(
              new Arithmetic(ScalarImplementation.ADD, "add"),
              new Arithmetic(ScalarImplementation.SUBTRACT, "subtract"),
              new Arithmetic(ScalarImplementation.MULTIPLY, "multiply"),
              new Arithmetic(ScalarImplementation.DIVIDE, "divide"),
              new Arithmetic(ScalarImplementation.MODULO, "modulo"))) {
        boolean divides =
            arithmetic.implementation() == ScalarImplementation.DIVIDE
                || arithmetic.implementation() == ScalarImplementation.MODULO;
        // Version 2: INT128_MIN operands and results are exact where representable.
        boolean exactMinimum =
            type == PhysicalTypeId.INT128
                && arithmetic.implementation() != ScalarImplementation.ADD;
        table.add(
            descriptor(
                arithmetic.implementation(),
                new KernelMethod("Int128Definitions", arithmetic.method() + suffix),
                List.of(type, type),
                type,
                NullRule.PROPAGATE,
                divides ? ErrorBehavior.RUNTIME : ErrorBehavior.OVERFLOW,
                VectorCapability.PRIMITIVE_LANES,
                divides ? 16 : 2,
                exactMinimum ? 2 : 1,
                type == PhysicalTypeId.INT128 ? int128Source : "src/common/types/uint128_t.cpp"));
      }
      // UINT128 version 2: negation is checked.
      table.add(
          descriptor(
              ScalarImplementation.NEGATE,
              new KernelMethod("Int128Definitions", "negate" + suffix),
              List.of(type),
              type,
              NullRule.PROPAGATE,
              ErrorBehavior.OVERFLOW,
              VectorCapability.PRIMITIVE_LANES,
              2,
              type == PhysicalTypeId.INT128 ? 1 : 2,
              "src/function/arithmetic/negate.cpp"));
    }
    // Casts to and from the 128-bit types: every integer width, both 128-bit types and the
    // floating types.
    List<PhysicalTypeId> numeric = new ArrayList<>(INTEGER_WIDTHS);
    numeric.addAll(WIDE);
    numeric.addAll(FLOATING);
    String castSource = "src/include/function/cast/functions/cast_functions.h";
    for (PhysicalTypeId target : WIDE) {
      for (PhysicalTypeId source : numeric) {
        table.add(
            descriptor(
                target == PhysicalTypeId.INT128
                    ? ScalarImplementation.CAST_TO_INT128
                    : ScalarImplementation.CAST_TO_UINT128,
                new KernelMethod(
                    "Int128Definitions",
                    "cast" + numericSuffix(source) + "To" + wideSuffix(target)),
                List.of(source),
                target,
                NullRule.PROPAGATE,
                wideCastFails(source, target) ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                2,
                // Version 2: a floating source rounds before the range check.
                target == PhysicalTypeId.UINT128 && FLOATING.contains(source) ? 2 : 1,
                castSource));
      }
    }
    for (PhysicalTypeId source : WIDE) {
      for (PhysicalTypeId target : INTEGER_WIDTHS) {
        table.add(
            descriptor(
                castImplementation(target),
                new KernelMethod(
                    "Int128Definitions",
                    "cast" + wideSuffix(source) + "To" + integerSuffix(target)),
                List.of(source),
                target,
                NullRule.PROPAGATE,
                ErrorBehavior.OVERFLOW,
                VectorCapability.PRIMITIVE_LANES,
                2,
                castSource));
      }
      for (PhysicalTypeId target : FLOATING) {
        table.add(
            descriptor(
                target == PhysicalTypeId.DOUBLE
                    ? ScalarImplementation.CAST_TO_DOUBLE
                    : ScalarImplementation.CAST_TO_FLOAT,
                new KernelMethod(
                    "Int128Definitions",
                    "cast" + wideSuffix(source) + "To" + floatingSuffix(target)),
                List.of(source),
                target,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                2,
                castSource));
      }
    }
    decimalDescriptors(table, numeric);
    exactComparisonDescriptors(table, comparisons);
    for (PhysicalTypeId type : WIDE) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
      table.add(aggregate(ScalarImplementation.SUM, List.of(type), type, "sum"));
      table.add(aggregate(ScalarImplementation.AVG, List.of(type), PhysicalTypeId.DOUBLE, "avg"));
      table.add(aggregate(ScalarImplementation.MIN, List.of(type), type, "min_max"));
      table.add(aggregate(ScalarImplementation.MAX, List.of(type), type, "min_max"));
    }
    // COLLECT: one descriptor per physical type its state stores, a nested element (a node,
    // relationship, struct or list) through its element store; the result is a list.
    for (PhysicalTypeId type :
        List.of(
            PhysicalTypeId.STRUCT,
            PhysicalTypeId.LIST,
            PhysicalTypeId.BOOL,
            PhysicalTypeId.INT8,
            PhysicalTypeId.INT16,
            PhysicalTypeId.INT32,
            PhysicalTypeId.INT64,
            PhysicalTypeId.INT128,
            PhysicalTypeId.UINT8,
            PhysicalTypeId.UINT16,
            PhysicalTypeId.UINT32,
            PhysicalTypeId.UINT64,
            PhysicalTypeId.UINT128,
            PhysicalTypeId.FLOAT,
            PhysicalTypeId.DOUBLE,
            PhysicalTypeId.INTERVAL,
            PhysicalTypeId.STRING)) {
      table.add(
          aggregate(ScalarImplementation.COLLECT, List.of(type), PhysicalTypeId.LIST, "collect"));
    }
    // An unsigned width sums to UINT128, now a query type.
    for (PhysicalTypeId type : INTEGER_WIDTHS) {
      if (unsignedWidth(type)) {
        table.add(
            aggregate(ScalarImplementation.SUM, List.of(type), PhysicalTypeId.UINT128, "sum"));
      }
    }
  }

  /**
   * The decimal kernels: {@code +} and {@code -} per physical width with the result bound, {@code
   * *} per operand and result width, and the casts to, between and from decimals with their
   * factors. A constant is two words when the computation is 128-bit.
   */
  private static void decimalDescriptors(
      List<KernelDescriptor> table, List<PhysicalTypeId> numeric) {
    String source = "src/function/arithmetic/vector_arithmetic_functions.cpp";
    String castSource = "src/include/function/cast/functions/cast_decimal.h";
    for (ScalarImplementation implementation :
        List.of(ScalarImplementation.DECIMAL_ADD, ScalarImplementation.DECIMAL_SUBTRACT)) {
      String method = implementation == ScalarImplementation.DECIMAL_ADD ? "add" : "subtract";
      for (PhysicalTypeId width : DECIMAL_WIDTHS) {
        table.add(
            decimalDescriptor(
                implementation,
                method + decimalSuffix(width),
                List.of(width, width),
                width,
                ErrorBehavior.OVERFLOW,
                bound(width),
                source));
      }
    }
    for (PhysicalTypeId left : DECIMAL_WIDTHS) {
      for (PhysicalTypeId right : DECIMAL_WIDTHS) {
        for (PhysicalTypeId result : DECIMAL_WIDTHS) {
          if (!multiplies(left, right, result)) {
            continue;
          }
          table.add(
              decimalDescriptor(
                  ScalarImplementation.DECIMAL_MULTIPLY,
                  "multiply"
                      + decimalSuffix(left)
                      + "By"
                      + decimalBits(right)
                      + "To"
                      + decimalBits(result),
                  List.of(left, right),
                  result,
                  ErrorBehavior.NEVER,
                  List.of(),
                  source));
        }
      }
    }
    // Quotients of operands widened to 128 bits, one kernel per result width; a quotient's
    // precision is at least 8.
    for (PhysicalTypeId result :
        List.of(PhysicalTypeId.INT32, PhysicalTypeId.INT64, PhysicalTypeId.INT128)) {
      List<KernelConstant> constants = new ArrayList<>();
      constants.add(KernelConstant.EXPONENT);
      constants.addAll(bound(result));
      table.add(
          decimalDescriptor(
              ScalarImplementation.DECIMAL_DIVIDE,
              "divideDecimal128To" + decimalBits(result),
              List.of(PhysicalTypeId.INT128, PhysicalTypeId.INT128),
              result,
              ErrorBehavior.RUNTIME,
              constants,
              source));
    }
    // Remainders of operands widened to 128 bits, one kernel per result width.
    for (PhysicalTypeId result : DECIMAL_WIDTHS) {
      table.add(
          decimalDescriptor(
              ScalarImplementation.DECIMAL_MODULO,
              "moduloDecimal128To" + decimalBits(result),
              List.of(PhysicalTypeId.INT128, PhysicalTypeId.INT128),
              result,
              ErrorBehavior.RUNTIME,
              List.of(KernelConstant.SCALE_DIFFERENCE),
              source));
    }
    // Products capped at precision 38: one narrow and one 128-bit operand,
    // checked against the result bound.
    for (PhysicalTypeId narrow :
        List.of(PhysicalTypeId.INT16, PhysicalTypeId.INT32, PhysicalTypeId.INT64)) {
      for (boolean narrowLeft : new boolean[] {true, false}) {
        PhysicalTypeId left = narrowLeft ? narrow : PhysicalTypeId.INT128;
        PhysicalTypeId right = narrowLeft ? PhysicalTypeId.INT128 : narrow;
        table.add(
            decimalDescriptor(
                ScalarImplementation.DECIMAL_MULTIPLY_CAPPED,
                "multiply" + decimalSuffix(left) + "By" + decimalBits(right) + "To128Capped",
                List.of(left, right),
                PhysicalTypeId.INT128,
                ErrorBehavior.OVERFLOW,
                bound(PhysicalTypeId.INT128),
                source));
      }
    }
    for (PhysicalTypeId from : numeric) {
      for (PhysicalTypeId to : DECIMAL_WIDTHS) {
        List<KernelConstant> constants = new ArrayList<>(factor(to == PhysicalTypeId.INT128));
        constants.addAll(bound(to));
        table.add(
            decimalDescriptor(
                ScalarImplementation.CAST_TO_DECIMAL,
                "cast" + numericSuffix(from) + "To" + decimalSuffix(to),
                List.of(from),
                to,
                ErrorBehavior.OVERFLOW,
                constants,
                castSource));
      }
    }
    for (ScalarImplementation rescale :
        List.of(ScalarImplementation.DECIMAL_UPSCALE, ScalarImplementation.DECIMAL_DOWNSCALE)) {
      String direction = rescale == ScalarImplementation.DECIMAL_UPSCALE ? "upscale" : "downscale";
      for (PhysicalTypeId from : DECIMAL_WIDTHS) {
        for (PhysicalTypeId to : DECIMAL_WIDTHS) {
          List<KernelConstant> constants =
              new ArrayList<>(factor(from == PhysicalTypeId.INT128 || to == PhysicalTypeId.INT128));
          constants.addAll(bound(to));
          constants.add(KernelConstant.SOURCE_SCALE);
          if (rescale == ScalarImplementation.DECIMAL_DOWNSCALE) {
            constants.addAll(
                factorReciprocal(from == PhysicalTypeId.INT128 || to == PhysicalTypeId.INT128));
          }
          table.add(
              decimalDescriptor(
                  rescale,
                  direction + decimalSuffix(from) + "To" + decimalSuffix(to),
                  List.of(from),
                  to,
                  ErrorBehavior.OVERFLOW,
                  constants,
                  castSource));
        }
      }
    }
    for (PhysicalTypeId from : DECIMAL_WIDTHS) {
      for (PhysicalTypeId to : numeric) {
        boolean fails =
            !FLOATING.contains(to)
                && to != PhysicalTypeId.INT128
                && !(to == PhysicalTypeId.INT64 && from != PhysicalTypeId.INT128);
        // Version 2: an INT128-backed decimal casts to UINT128.
        table.add(
            decimalDescriptor(
                ScalarImplementation.CAST_FROM_DECIMAL,
                "cast" + decimalSuffix(from) + "To" + numericSuffix(to),
                List.of(from),
                to,
                fails ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
                FLOATING.contains(to)
                    ? factor(from == PhysicalTypeId.INT128)
                    : dividingFactor(from == PhysicalTypeId.INT128),
                from == PhysicalTypeId.INT128 && to == PhysicalTypeId.UINT128 ? 2 : 1,
                castSource));
      }
    }
  }

  /**
   * The exact comparisons between mismatched exact types, where native compares {@code DOUBLE}
   * casts: per comparison, {@code INT128} with {@code UINT128} and {@code UINT128} with {@code
   * INT128}, the unsigned operand scaled by the signed one's decimal scale, and the {@code
   * DECIMAL_*} refinements over two {@code INT128}-backed values at different scales, each operand
   * scaled to the other's scale. The signed operand of a mixed pair is an {@code INT128} or a
   * decimal of precision above 18, as the binder casts it.
   */
  private static void exactComparisonDescriptors(
      List<KernelDescriptor> table, List<ScalarImplementation> comparisons) {
    String source = "src/include/function/comparison/comparison_functions.h";
    for (ScalarImplementation comparison : comparisons) {
      String name = comparisonName(comparison);
      table.add(
          exactComparison(
              comparison,
              new KernelMethod("Int128Definitions", name + "Int128UInt128"),
              List.of(PhysicalTypeId.INT128, PhysicalTypeId.UINT128),
              List.of(KernelConstant.RIGHT_FACTOR_LOW, KernelConstant.RIGHT_FACTOR_HIGH),
              source));
      table.add(
          exactComparison(
              comparison,
              new KernelMethod("Int128Definitions", name + "UInt128Int128"),
              List.of(PhysicalTypeId.UINT128, PhysicalTypeId.INT128),
              List.of(KernelConstant.LEFT_FACTOR_LOW, KernelConstant.LEFT_FACTOR_HIGH),
              source));
      table.add(
          exactComparison(
              comparison.scaledComparison(),
              new KernelMethod("DecimalDefinitions", name + "Decimal128Scaled"),
              List.of(PhysicalTypeId.INT128, PhysicalTypeId.INT128),
              List.of(
                  KernelConstant.LEFT_FACTOR_LOW,
                  KernelConstant.LEFT_FACTOR_HIGH,
                  KernelConstant.RIGHT_FACTOR_LOW,
                  KernelConstant.RIGHT_FACTOR_HIGH),
              source));
    }
  }

  private static KernelDescriptor exactComparison(
      ScalarImplementation implementation,
      KernelMethod definition,
      List<PhysicalTypeId> inputTypes,
      List<KernelConstant> constants,
      String nativeSource) {
    return new KernelDescriptor(
        implementation,
        definition,
        inputTypes,
        PhysicalTypeId.BOOL,
        NullRule.PROPAGATE,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        VectorCapability.PRIMITIVE_LANES,
        4,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        "",
        nativeSource,
        constants);
  }

  private static KernelDescriptor decimalDescriptor(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      ErrorBehavior errorBehavior,
      List<KernelConstant> constants,
      String nativeSource) {
    return decimalDescriptor(
        implementation, method, inputTypes, outputType, errorBehavior, constants, 1, nativeSource);
  }

  private static KernelDescriptor decimalDescriptor(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      ErrorBehavior errorBehavior,
      List<KernelConstant> constants,
      int kernelVersion,
      String nativeSource) {
    return new KernelDescriptor(
        implementation,
        new KernelMethod("DecimalDefinitions", method),
        inputTypes,
        outputType,
        NullRule.PROPAGATE,
        errorBehavior,
        SideEffect.NONE,
        VectorCapability.PRIMITIVE_LANES,
        inputTypes.contains(PhysicalTypeId.INT128) || outputType == PhysicalTypeId.INT128 ? 4 : 2,
        kernelVersion,
        FunctionOverload.CODEGEN_ABI_VERSION,
        "",
        nativeSource,
        constants);
  }

  private static List<KernelConstant> bound(PhysicalTypeId result) {
    return result == PhysicalTypeId.INT128
        ? List.of(KernelConstant.BOUND_LOW, KernelConstant.BOUND_HIGH)
        : List.of(KernelConstant.BOUND);
  }

  /**
   * The reciprocal of the factor a definition divides by, after its other constants: a one-word
   * computation's {@code DivisorMagic} magic number and shift, a two-word one's {@code
   * int128Reciprocal} and shift.
   */
  private static List<KernelConstant> factorReciprocal(boolean wide) {
    return wide
        ? List.of(KernelConstant.FACTOR_RECIPROCAL, KernelConstant.FACTOR_RECIPROCAL_SHIFT)
        : List.of(KernelConstant.FACTOR_MAGIC, KernelConstant.FACTOR_SHIFT);
  }

  /** The factor of a definition that only divides by it, followed by its reciprocal. */
  private static List<KernelConstant> dividingFactor(boolean wide) {
    List<KernelConstant> constants = new ArrayList<>(factor(wide));
    constants.addAll(factorReciprocal(wide));
    return constants;
  }

  private static List<KernelConstant> factor(boolean wide) {
    return wide
        ? List.of(KernelConstant.FACTOR_LOW, KernelConstant.FACTOR_HIGH)
        : List.of(KernelConstant.FACTOR);
  }

  /**
   * Whether some {@code DECIMAL(p1, s1) * DECIMAL(p2, s2)} of the operand widths has its {@code
   * DECIMAL(p1 + p2 + 1, s1 + s2)} result in {@code result}'s width, within precision 38.
   */
  private static boolean multiplies(
      PhysicalTypeId left, PhysicalTypeId right, PhysicalTypeId result) {
    for (int p1 = minimumPrecision(left); p1 <= maximumPrecision(left); p1++) {
      for (int p2 = minimumPrecision(right); p2 <= maximumPrecision(right); p2++) {
        int precision = p1 + p2 + 1;
        if (precision <= LogicalType.MAX_DECIMAL_PRECISION
            && LogicalType.decimalPhysicalType(precision) == result) {
          return true;
        }
      }
    }
    return false;
  }

  private static int minimumPrecision(PhysicalTypeId width) {
    return switch (decimalBits(width)) {
      case 16 -> 1;
      case 32 -> 5;
      case 64 -> 10;
      default -> 19;
    };
  }

  private static int maximumPrecision(PhysicalTypeId width) {
    return switch (decimalBits(width)) {
      case 16 -> 4;
      case 32 -> 9;
      case 64 -> 18;
      default -> 38;
    };
  }

  private static int decimalBits(PhysicalTypeId width) {
    return width.width() * Byte.SIZE;
  }

  private static String decimalSuffix(PhysicalTypeId width) {
    return "Decimal" + decimalBits(width);
  }

  private static String wideSuffix(PhysicalTypeId type) {
    return type == PhysicalTypeId.INT128 ? "Int128" : "UInt128";
  }

  /** The definition-name suffix of an integer, 128-bit or floating type. */
  private static String numericSuffix(PhysicalTypeId type) {
    if (WIDE.contains(type)) {
      return wideSuffix(type);
    }
    return FLOATING.contains(type) ? floatingSuffix(type) : integerSuffix(type);
  }

  /** Whether some value of {@code source} fails the cast to a 128-bit {@code target}. */
  private static boolean wideCastFails(PhysicalTypeId source, PhysicalTypeId target) {
    if (FLOATING.contains(source)) {
      return true;
    }
    if (source == target) {
      return false;
    }
    return target == PhysicalTypeId.UINT128
        ? !unsignedWidth(source)
        : source == PhysicalTypeId.UINT128;
  }

  /**
   * The descriptor of {@code implementation} over {@code inputTypes} with {@code outputType}: the
   * decimal kernels share inputs and differ in their result width.
   */
  public static Optional<KernelDescriptor> lookup(
      ScalarImplementation implementation, List<PhysicalTypeId> types, PhysicalTypeId outputType) {
    List<PhysicalTypeId> inputTypes = asKernelTypes(types);
    for (KernelDescriptor descriptor : ALL) {
      if (descriptor.implementation() == implementation
          && descriptor.inputTypes().equals(inputTypes)
          && descriptor.outputType() == outputType) {
        return Optional.of(descriptor);
      }
    }
    return Optional.empty();
  }

  /**
   * The kernel of a bound function over operands of {@code inputs} with result {@code output}: the
   * kernel of the overload's implementation over the operands' physical types, except that a
   * decimal {@code +}, {@code -} or {@code *} takes the decimal kernel of its result width, and a
   * cast to, from or between decimals takes the decimal cast kernel; {@code %}, negation and
   * comparisons of decimals are their physical integer kernels. A cast among {@code DATE} and the
   * timestamp types takes the kernel of its source and target logical types ({@link
   * #temporalCast}).
   */
  public static Optional<KernelDescriptor> forTypes(
      ScalarImplementation implementation, List<LogicalType> inputs, LogicalType output) {
    if (implementation.isTemporalCast()) {
      return temporalCast(inputs.getFirst().id(), output.id());
    }
    if (implementation.choosesKernelByResult()) {
      return lookup(implementation, List.of(PhysicalTypeId.LIST), output.physicalType());
    }
    List<PhysicalTypeId> physical = new ArrayList<>(inputs.size());
    boolean decimalInput = false;
    for (LogicalType input : inputs) {
      // A decimal's physical type depends on its precision, so it comes from the complete type.
      physical.add(
          input.physicalType() == PhysicalTypeId.JSON
              ? PhysicalTypeId.STRING
              : input.physicalType());
      decimalInput |= input.id() == LogicalTypeId.DECIMAL;
    }
    boolean decimalOutput = output.id() == LogicalTypeId.DECIMAL;
    ScalarImplementation refined = implementation;
    if (decimalOutput && implementation == ScalarImplementation.ADD) {
      refined = ScalarImplementation.DECIMAL_ADD;
    } else if (decimalOutput && implementation == ScalarImplementation.SUBTRACT) {
      refined = ScalarImplementation.DECIMAL_SUBTRACT;
    } else if (decimalOutput && implementation == ScalarImplementation.MULTIPLY) {
      refined =
          isCappedProduct(inputs, output)
              ? ScalarImplementation.DECIMAL_MULTIPLY_CAPPED
              : ScalarImplementation.DECIMAL_MULTIPLY;
    } else if (decimalOutput && implementation == ScalarImplementation.DIVIDE) {
      refined = ScalarImplementation.DECIMAL_DIVIDE;
    } else if (decimalOutput
        && implementation == ScalarImplementation.MODULO
        && !(inputs.get(0).equals(output) && inputs.get(1).equals(output))) {
      // Operands of the result type take the integer remainder of their physical type.
      refined = ScalarImplementation.DECIMAL_MODULO;
    } else if (decimalInput && implementation == ScalarImplementation.CAST_TO_DECIMAL) {
      refined =
          scale(output) >= scale(inputs.getFirst())
              ? ScalarImplementation.DECIMAL_UPSCALE
              : ScalarImplementation.DECIMAL_DOWNSCALE;
    } else if (decimalInput && ScalarImplementation.CAST_FROM_DECIMAL.evaluates(implementation)) {
      refined = ScalarImplementation.CAST_FROM_DECIMAL;
    } else if (isScaledComparison(implementation, inputs)) {
      refined = implementation.scaledComparison();
    }
    if (refined != implementation || refined == ScalarImplementation.CAST_TO_DECIMAL) {
      return lookup(refined, physical, output.physicalType());
    }
    return lookup(implementation, physical);
  }

  /**
   * Whether a decimal product's precision is capped below {@code p1 + p2 + 1}, which the {@code
   * DECIMAL_MULTIPLY_CAPPED} kernels check.
   */
  private static boolean isCappedProduct(List<LogicalType> inputs, LogicalType output) {
    return inputs.size() == 2
        && inputs.get(0).extraTypeInfo() instanceof LogicalType.DecimalTypeInfo left
        && inputs.get(1).extraTypeInfo() instanceof LogicalType.DecimalTypeInfo right
        && precision(output) < left.precision() + right.precision() + 1;
  }

  /**
   * Whether a comparison compares two {@code INT128}-backed values at different scales, which the
   * {@code DECIMAL_*} comparisons refine.
   */
  private static boolean isScaledComparison(
      ScalarImplementation implementation, List<LogicalType> inputs) {
    if (inputs.size() != 2) {
      return false;
    }
    if (!implementation.isComparison()) {
      return false;
    }
    LogicalType left = inputs.get(0);
    LogicalType right = inputs.get(1);
    return left.physicalType() == PhysicalTypeId.INT128
        && right.physicalType() == PhysicalTypeId.INT128
        && scaleOrZero(left) != scaleOrZero(right);
  }

  /** A decimal's scale, or 0 for every other type. */
  private static int scaleOrZero(LogicalType type) {
    return type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo info ? info.scale() : 0;
  }

  /**
   * The values of {@code descriptor}'s constants for an expression whose operands have the types
   * {@code inputs} (the first is the source operand of a cast) and whose result has type {@code
   * result}, in argument order.
   *
   * @throws IllegalArgumentException when a decimal constant meets a non-decimal type
   */
  public static long[] constants(
      KernelDescriptor descriptor, List<LogicalType> inputs, LogicalType result) {
    LogicalType source = inputs.getFirst();
    long[] values = new long[descriptor.constants().size()];
    for (int i = 0; i < values.length; i++) {
      values[i] =
          switch (descriptor.constants().get(i)) {
            case BOUND -> Int128Math.pow10Low(precision(result));
            case BOUND_LOW -> Int128Math.pow10Low(precision(result));
            case BOUND_HIGH -> Int128Math.pow10High(precision(result));
            case FACTOR -> Int128Math.pow10Low(factorExponent(descriptor, source, result));
            case FACTOR_LOW -> Int128Math.pow10Low(factorExponent(descriptor, source, result));
            case FACTOR_HIGH -> Int128Math.pow10High(factorExponent(descriptor, source, result));
            case FACTOR_MAGIC ->
                DivisorMagic.magic(Int128Math.pow10Low(factorExponent(descriptor, source, result)));
            case FACTOR_SHIFT ->
                DivisorMagic.shift(Int128Math.pow10Low(factorExponent(descriptor, source, result)));
            case FACTOR_RECIPROCAL -> {
              int exponent = factorExponent(descriptor, source, result);
              yield DivisorMagic.int128Reciprocal(
                  Int128Math.pow10Low(exponent), Int128Math.pow10High(exponent));
            }
            case FACTOR_RECIPROCAL_SHIFT -> {
              int exponent = factorExponent(descriptor, source, result);
              yield DivisorMagic.int128Shift(
                  Int128Math.pow10Low(exponent), Int128Math.pow10High(exponent));
            }
            case SOURCE_SCALE -> scale(source);
            case EXPONENT -> scale(result) - scale(inputs.get(0)) + scale(inputs.get(1));
            case SCALE_DIFFERENCE -> scale(inputs.get(1)) - scale(inputs.get(0));
            case LEFT_FACTOR_LOW -> Int128Math.pow10Low(scaleGap(inputs.get(1), inputs.get(0)));
            case LEFT_FACTOR_HIGH -> Int128Math.pow10High(scaleGap(inputs.get(1), inputs.get(0)));
            case RIGHT_FACTOR_LOW -> Int128Math.pow10Low(scaleGap(inputs.get(0), inputs.get(1)));
            case RIGHT_FACTOR_HIGH -> Int128Math.pow10High(scaleGap(inputs.get(0), inputs.get(1)));
          };
    }
    return values;
  }

  /**
   * The exponent of the factor that scales the operand of type {@code scaled} to the scale of the
   * operand of type {@code other}: their scale difference when {@code other}'s scale is larger,
   * else 0.
   */
  private static int scaleGap(LogicalType other, LogicalType scaled) {
    return Math.max(0, scaleOrZero(other) - scaleOrZero(scaled));
  }

  private static int factorExponent(
      KernelDescriptor descriptor, LogicalType source, LogicalType result) {
    if (descriptor.implementation() == ScalarImplementation.CAST_TO_DECIMAL) {
      return scale(result);
    }
    if (descriptor.implementation() == ScalarImplementation.CAST_FROM_DECIMAL
        || descriptor.implementation() == ScalarImplementation.DECIMAL_FLOOR
        || descriptor.implementation() == ScalarImplementation.DECIMAL_CEIL) {
      return scale(source);
    }
    if (descriptor.implementation() == ScalarImplementation.DECIMAL_UPSCALE
        || descriptor.implementation() == ScalarImplementation.DECIMAL_DOWNSCALE) {
      return Math.abs(scale(result) - scale(source));
    }
    throw new IllegalArgumentException(descriptor.implementation() + " has no factor");
  }

  private static int precision(LogicalType type) {
    return decimalInfo(type).precision();
  }

  private static int scale(LogicalType type) {
    return decimalInfo(type).scale();
  }

  private static LogicalType.DecimalTypeInfo decimalInfo(LogicalType type) {
    if (!(type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo info)) {
      throw new IllegalArgumentException(type + " is not a decimal");
    }
    return info;
  }

  /**
   * The {@code FLOAT} and {@code DOUBLE} kernels, after every earlier descriptor: the six
   * comparisons, the unchecked arithmetic and {@code ^}, the casts between integer and floating
   * types, and the aggregate inputs. A float to integer cast fails as {@code OVERFLOW}. {@code <}
   * and {@code <=} are version 2: IEEE instead of native's negations.
   */
  private static void floatingDescriptors(
      List<KernelDescriptor> table, List<ScalarImplementation> comparisons) {
    for (ScalarImplementation comparison : comparisons) {
      boolean ieeeLess =
          comparison == ScalarImplementation.LESS_THAN
              || comparison == ScalarImplementation.LESS_THAN_EQUALS;
      for (PhysicalTypeId type : FLOATING) {
        table.add(
            descriptor(
                comparison,
                comparisonDefinition(comparison, type),
                List.of(type, type),
                PhysicalTypeId.BOOL,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                1,
                ieeeLess ? 2 : 1,
                "src/include/function/comparison/comparison_functions.h"));
      }
    }
    record Arithmetic(ScalarImplementation implementation, String method, String source) {}
    List<Arithmetic> binary =
        List.of(
            new Arithmetic(ScalarImplementation.ADD, "add", "src/function/arithmetic/add.cpp"),
            new Arithmetic(
                ScalarImplementation.SUBTRACT, "subtract", "src/function/arithmetic/subtract.cpp"),
            new Arithmetic(
                ScalarImplementation.MULTIPLY, "multiply", "src/function/arithmetic/multiply.cpp"),
            new Arithmetic(
                ScalarImplementation.DIVIDE, "divide", "src/function/arithmetic/divide.cpp"),
            new Arithmetic(
                ScalarImplementation.MODULO, "modulo", "src/function/arithmetic/modulo.cpp"));
    for (PhysicalTypeId type : FLOATING) {
      String suffix = floatingSuffix(type);
      for (Arithmetic arithmetic : binary) {
        table.add(
            descriptor(
                arithmetic.implementation(),
                new KernelMethod("ArithmeticDefinitions", arithmetic.method() + suffix),
                List.of(type, type),
                type,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                1,
                arithmetic.source()));
      }
      table.add(
          descriptor(
              ScalarImplementation.NEGATE,
              new KernelMethod("ArithmeticDefinitions", "negate" + suffix),
              List.of(type),
              type,
              NullRule.PROPAGATE,
              ErrorBehavior.NEVER,
              VectorCapability.PRIMITIVE_LANES,
              1,
              "src/function/arithmetic/negate.cpp"));
    }
    table.add(
        descriptor(
            ScalarImplementation.POWER,
            new KernelMethod("ArithmeticDefinitions", "powerDouble"),
            List.of(PhysicalTypeId.DOUBLE, PhysicalTypeId.DOUBLE),
            PhysicalTypeId.DOUBLE,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.SCALAR_ONLY,
            8,
            "src/include/function/arithmetic/arithmetic_functions.h"));
    String casts = "src/include/function/cast/functions/cast_functions.h";
    for (PhysicalTypeId target : FLOATING) {
      ScalarImplementation implementation =
          target == PhysicalTypeId.DOUBLE
              ? ScalarImplementation.CAST_TO_DOUBLE
              : ScalarImplementation.CAST_TO_FLOAT;
      List<PhysicalTypeId> sources = new ArrayList<>(INTEGER_WIDTHS);
      sources.addAll(FLOATING);
      for (PhysicalTypeId source : sources) {
        String from = FLOATING.contains(source) ? floatingSuffix(source) : integerSuffix(source);
        table.add(
            descriptor(
                implementation,
                new KernelMethod("CastDefinitions", "cast" + from + "To" + floatingSuffix(target)),
                List.of(source),
                target,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                1,
                casts));
      }
    }
    for (PhysicalTypeId target : INTEGER_WIDTHS) {
      for (PhysicalTypeId source : FLOATING) {
        table.add(
            descriptor(
                castImplementation(target),
                new KernelMethod(
                    "CastDefinitions",
                    "cast" + floatingSuffix(source) + "To" + integerSuffix(target)),
                List.of(source),
                target,
                NullRule.PROPAGATE,
                ErrorBehavior.OVERFLOW,
                VectorCapability.PRIMITIVE_LANES,
                1,
                // Version 2: the rounded value is range-checked.
                2,
                casts));
      }
    }
    for (PhysicalTypeId type : FLOATING) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
      table.add(aggregate(ScalarImplementation.SUM, List.of(type), PhysicalTypeId.DOUBLE, "sum"));
      table.add(aggregate(ScalarImplementation.AVG, List.of(type), PhysicalTypeId.DOUBLE, "avg"));
      table.add(aggregate(ScalarImplementation.MIN, List.of(type), type, "min_max"));
      table.add(aggregate(ScalarImplementation.MAX, List.of(type), type, "min_max"));
    }
  }

  /** The definition-name suffix of a floating type. */
  private static String floatingSuffix(PhysicalTypeId type) {
    return type == PhysicalTypeId.DOUBLE ? "Double" : "Float";
  }

  private static final String READS_ELEMENTS =
      "reads a list operand's element domain, and the fused stage ABI has no borrowed structural"
          + " operand";
  private static final String WRITES_LIST =
      "produces a variable-length list, and the fused stage ABI has no child-domain output cursor";
  private static final String WRITES_ARRAY =
      "produces a fixed-size array, and the fused stage ABI has no child-domain output cursor";
  private static final String COPIES_ELEMENT =
      "copies a list element of any element type, and the fused stage ABI has no structural"
          + " operand or nested output";
  private static final String SWITCHES_DOMAIN =
      "evaluates its lambda in the list's element domain, and a fused stage cannot switch row"
          + " domains";

  /**
   * The list and array kernels ({@code src/function/list}, {@code src/function/array}): one
   * descriptor per overload and physical element type, each naming one {@code ListDefinitions}
   * method and the reason the fused stage ABI cannot inline it. List operands are {@code LIST} or
   * {@code ARRAY}; an element operand a list receives whole is {@code ANY}. The lambda functions
   * run through the list lambda evaluator and name no definition.
   */
  private static void listDescriptors(
      List<KernelDescriptor> table, List<ScalarImplementation> comparisons) {
    PhysicalTypeId list = PhysicalTypeId.LIST;
    PhysicalTypeId array = PhysicalTypeId.ARRAY;
    PhysicalTypeId any = PhysicalTypeId.ANY;
    PhysicalTypeId int64 = PhysicalTypeId.INT64;
    String creation = "src/function/list/list_creation.cpp";
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_CREATION,
            "create",
            List.of(any),
            list,
            WRITES_LIST,
            creation));
    table.add(
        listDescriptor(
            ScalarImplementation.ARRAY_VALUE,
            "create",
            List.of(any),
            array,
            WRITES_ARRAY,
            "src/function/array/array_value.cpp"));
    for (PhysicalTypeId operand : List.of(list, array)) {
      table.add(
          listDescriptor(
              ScalarImplementation.LIST_SIZE,
              "size",
              List.of(operand),
              int64,
              READS_ELEMENTS,
              "src/function/list/size_function.cpp"));
      table.add(
          listDescriptor(
              ScalarImplementation.LIST_EXTRACT,
              "extract",
              List.of(operand, int64),
              any,
              COPIES_ELEMENT,
              "src/include/function/list/functions/list_extract_function.h"));
      table.add(
          listDescriptor(
              ScalarImplementation.LIST_SLICE,
              "slice",
              List.of(operand, int64, int64),
              list,
              WRITES_LIST,
              "src/function/list/list_slice_function.cpp"));
    }
    List<PhysicalTypeId> elements =
        List.of(
            PhysicalTypeId.BOOL,
            int64,
            PhysicalTypeId.INT32,
            PhysicalTypeId.STRING,
            PhysicalTypeId.INTERNAL_ID,
            list,
            array,
            PhysicalTypeId.STRUCT);
    for (PhysicalTypeId element : elements) {
      String suffix = elementSuffix(element);
      table.add(
          listDescriptor(
              ScalarImplementation.LIST_CONTAINS,
              "contains" + suffix,
              List.of(list, element),
              PhysicalTypeId.BOOL,
              READS_ELEMENTS,
              "src/function/list/list_contains_function.cpp"));
      table.add(
          listDescriptor(
              ScalarImplementation.LIST_POSITION,
              "position" + suffix,
              List.of(list, element),
              int64,
              READS_ELEMENTS,
              "src/include/function/list/functions/list_position_function.h"));
    }
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_POSITION,
            "positionOfOtherType",
            List.of(list, any),
            int64,
            READS_ELEMENTS,
            "src/include/function/list/functions/list_position_function.h"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_CONCAT,
            "concat",
            List.of(list, list),
            list,
            WRITES_LIST,
            "src/function/list/list_concat_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_APPEND,
            "append",
            List.of(list, any),
            list,
            WRITES_LIST,
            "src/function/list/list_append_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_PREPEND,
            "prepend",
            List.of(list, any),
            list,
            WRITES_LIST,
            "src/function/list/list_prepend_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_REVERSE,
            "reverse",
            List.of(list),
            list,
            WRITES_LIST,
            "src/function/list/list_reverse_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.RANGE,
            "range",
            List.of(int64, int64),
            list,
            WRITES_LIST,
            "src/function/list/list_range_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.RANGE,
            "rangeWithStep",
            List.of(int64, int64, int64),
            list,
            WRITES_LIST,
            "src/function/list/list_range_function.cpp"));
    for (PhysicalTypeId type : NARROW_AND_UNSIGNED_AND_INT32) {
      String suffix = integerSuffix(type);
      table.add(
          listDescriptor(
              ScalarImplementation.RANGE,
              "range" + suffix,
              List.of(type, type),
              list,
              WRITES_LIST,
              "src/function/list/list_range_function.cpp"));
      table.add(
          listDescriptor(
              ScalarImplementation.RANGE,
              "rangeWithStep" + suffix,
              List.of(type, type, type),
              list,
              WRITES_LIST,
              "src/function/list/list_range_function.cpp"));
    }
    elementDescriptors(table);
    table.add(
        new KernelDescriptor(
            ScalarImplementation.LIST_REDUCE,
            KernelMethod.NONE,
            List.of(list, any),
            any,
            NullRule.PROPAGATE,
            ErrorBehavior.RUNTIME,
            SideEffect.NONE,
            VectorCapability.STRUCTURAL,
            8,
            1,
            FunctionOverload.CODEGEN_ABI_VERSION,
            SWITCHES_DOMAIN,
            "src/function/list/list_reduce.cpp",
            List.of()));
    for (ScalarImplementation lambda :
        List.of(ScalarImplementation.LIST_TRANSFORM, ScalarImplementation.LIST_FILTER)) {
      table.add(
          new KernelDescriptor(
              lambda,
              KernelMethod.NONE,
              List.of(list, any),
              list,
              NullRule.PROPAGATE,
              ErrorBehavior.NEVER,
              SideEffect.NONE,
              VectorCapability.STRUCTURAL,
              8,
              1,
              FunctionOverload.CODEGEN_ABI_VERSION,
              SWITCHES_DOMAIN,
              lambda == ScalarImplementation.LIST_TRANSFORM
                  ? "src/function/list/list_transform.cpp"
                  : "src/function/list/list_filter.cpp",
              List.of()));
    }
    // The quantifiers count true and null predicates in the lambda's element domain;
    // ListDefinitions holds their value and known definitions, which the list lambda evaluator
    // applies per list. Version 2: three-valued, null for a null body the others do not decide.
    String[][] quantifiers = {
      {"QUANTIFIER_ALL", "src/function/list/list_all.cpp"},
      {"QUANTIFIER_ANY", "src/function/list/list_any.cpp"},
      {"QUANTIFIER_NONE", "src/function/list/list_none.cpp"},
      {"QUANTIFIER_SINGLE", "src/function/list/list_single.cpp"}
    };
    for (String[] quantifier : quantifiers) {
      table.add(
          new KernelDescriptor(
              ScalarImplementation.valueOf(quantifier[0]),
              KernelMethod.NONE,
              List.of(list, any),
              PhysicalTypeId.BOOL,
              NullRule.PROPAGATE,
              ErrorBehavior.NEVER,
              SideEffect.NONE,
              VectorCapability.STRUCTURAL,
              8,
              2,
              FunctionOverload.CODEGEN_ABI_VERSION,
              SWITCHES_DOMAIN,
              quantifier[1],
              List.of()));
    }
    for (ScalarImplementation comparison : comparisons) {
      for (PhysicalTypeId operand : List.of(list, array)) {
        table.add(
            listDescriptor(
                comparison,
                comparisonMethod(comparison),
                List.of(operand, operand),
                PhysicalTypeId.BOOL,
                READS_ELEMENTS,
                "src/include/function/comparison/comparison_functions.h"));
      }
    }
  }

  private static final String WRITES_STRUCT =
      "produces a struct from per-field sources, and the fused stage ABI has no structural output"
          + " cursor";
  private static final String WRITES_UNION =
      "produces a dense union, and the fused stage ABI has no member-domain output cursor";
  private static final String READS_CHILDREN =
      "reads a struct or union operand's child views, and the fused stage ABI has no borrowed"
          + " structural operand";
  private static final String COPIES_CHILD =
      "copies a struct field or union member of any type, and the fused stage ABI has no"
          + " structural operand or nested output";
  private static final String WRITES_MAP =
      "produces a map's entry list, and the fused stage ABI has no child-domain output cursor";
  private static final String READS_LABEL_LIST =
      "reads the table-indexed label list's element domain, and the fused stage ABI has no"
          + " borrowed structural operand";
  private static final String WRITES_GRAPH_VALUE =
      "assembles a node or relationship value from per-field sources, and the fused stage ABI has"
          + " no structural output cursor";
  private static final String READS_MAP =
      "reads a map operand's entry domain into a list, and the fused stage ABI has neither a"
          + " borrowed structural operand nor a child-domain output cursor";

  /**
   * The struct, map and union kernels ({@code src/function/struct}, {@code src/function/map},
   * {@code src/function/union}): one descriptor per overload and physical key type, each naming one
   * {@code NestedDefinitions} method and the reason the fused stage ABI cannot inline it. A {@code
   * UNION}'s physical type is {@code STRUCT} and a {@code MAP}'s is {@code LIST}, so map size and
   * map comparisons are the list kernels; struct and union comparisons compose native {@code
   * Equals} and {@code GreaterThan}.
   */
  private static void nestedDescriptors(
      List<KernelDescriptor> table, List<ScalarImplementation> comparisons) {
    PhysicalTypeId struct = PhysicalTypeId.STRUCT;
    PhysicalTypeId list = PhysicalTypeId.LIST;
    PhysicalTypeId any = PhysicalTypeId.ANY;
    PhysicalTypeId string = PhysicalTypeId.STRING;
    table.add(
        new KernelDescriptor(
            ScalarImplementation.LABEL,
            new KernelMethod("NestedDefinitions", "label"),
            List.of(PhysicalTypeId.INTERNAL_ID, list),
            string,
            NullRule.PROPAGATE,
            ErrorBehavior.RUNTIME,
            SideEffect.NONE,
            VectorCapability.STRUCTURAL,
            8,
            1,
            FunctionOverload.CODEGEN_ABI_VERSION,
            READS_LABEL_LIST,
            "src/function/pattern/label_function.cpp",
            List.of()));
    table.add(
        new KernelDescriptor(
            ScalarImplementation.PATTERN_PACK,
            new KernelMethod("NestedDefinitions", "patternPack"),
            List.of(any),
            PhysicalTypeId.STRUCT,
            NullRule.NEVER_NULL,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            VectorCapability.STRUCTURAL,
            8,
            1,
            FunctionOverload.CODEGEN_ABI_VERSION,
            WRITES_GRAPH_VALUE,
            "src/expression_evaluator/pattern_evaluator.cpp",
            List.of()));
    table.add(
        new KernelDescriptor(
            ScalarImplementation.PROPERTIES_PACK,
            new KernelMethod("NestedDefinitions", "propertiesPack"),
            List.of(any),
            struct,
            NullRule.NEVER_NULL,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            VectorCapability.STRUCTURAL,
            8,
            1,
            FunctionOverload.CODEGEN_ABI_VERSION,
            WRITES_STRUCT,
            "src/function/struct/struct_extract_function.cpp",
            List.of()));
    table.add(
        descriptor(
            ScalarImplementation.OFFSET,
            new KernelMethod("NestedDefinitions", "offset"),
            List.of(PhysicalTypeId.INTERNAL_ID),
            PhysicalTypeId.INT64,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/function/vector_node_rel_functions.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.STRUCT_PACK,
            "structPack",
            List.of(any),
            struct,
            WRITES_STRUCT,
            "src/function/struct/struct_pack_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.STRUCT_EXTRACT,
            "structExtract",
            List.of(struct, string),
            any,
            COPIES_CHILD,
            "src/function/struct/struct_extract_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.MAP_CREATION,
            "mapCreate",
            List.of(list, list),
            list,
            WRITES_MAP,
            "src/function/map/map_creation_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.MAP_KEYS,
            "mapKeys",
            List.of(list),
            list,
            READS_MAP,
            "src/function/map/map_keys_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.MAP_VALUES,
            "mapValues",
            List.of(list),
            list,
            READS_MAP,
            "src/function/map/map_values_function.cpp"));
    for (PhysicalTypeId key :
        List.of(
            PhysicalTypeId.BOOL,
            PhysicalTypeId.INT64,
            PhysicalTypeId.INT32,
            string,
            PhysicalTypeId.INTERNAL_ID,
            list,
            PhysicalTypeId.ARRAY,
            struct)) {
      table.add(
          nestedDescriptor(
              ScalarImplementation.MAP_EXTRACT,
              "mapExtract" + elementSuffix(key),
              List.of(list, key),
              list,
              READS_MAP,
              "src/include/function/map/functions/map_extract_function.h"));
    }
    table.add(
        nestedDescriptor(
            ScalarImplementation.UNION_VALUE,
            "unionValue",
            List.of(any),
            struct,
            WRITES_UNION,
            "src/function/union/union_value_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.UNION_TAG,
            "unionTag",
            List.of(struct),
            string,
            READS_CHILDREN,
            "src/include/function/union/functions/union_tag.h"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.UNION_EXTRACT,
            "unionExtract",
            List.of(struct, string),
            any,
            COPIES_CHILD,
            "src/function/union/union_extract_function.cpp"));
    for (ScalarImplementation comparison : comparisons) {
      table.add(
          nestedDescriptor(
              comparison,
              comparisonMethod(comparison),
              List.of(struct, struct),
              PhysicalTypeId.BOOL,
              READS_CHILDREN,
              "src/function/comparison_functions.cpp"));
    }
  }

  /**
   * A struct, map or union kernel: structural capability; {@code STRUCT_PACK} and {@code
   * UNION_VALUE} never return null and read their arguments' nulls themselves, every other one
   * propagates a null operand; map creation can fail on a value.
   */
  private static final String WRITES_PATH =
      "assembles a path's node and relationship lists from its segments' values, and the fused"
          + " stage ABI has neither a structural output cursor nor a child-domain output cursor";

  private static final String COPIES_PATH_LIST =
      "copies a path's node or relationship list, and the fused stage ABI has no structural"
          + " operand or nested output";

  private static final String READS_PATH_IDS =
      "reads the element IDs of a path's list domain, and the fused stage ABI has no borrowed"
          + " structural operand";
  private static final String COPIES_ELEMENT_FIELD =
      "copies one field of every element of a graph list, and the fused stage ABI has neither a"
          + " borrowed structural operand nor a child-domain output cursor";

  /**
   * The path functions ({@code src/function/path}): the {@code NODES} and {@code RELS} struct
   * extracts, {@code IS_TRAIL} and {@code IS_ACYCLIC}, and the two-argument {@code PROPERTIES},
   * each naming one {@code NestedDefinitions} method.
   */
  private static void pathDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId struct = PhysicalTypeId.STRUCT;
    PhysicalTypeId list = PhysicalTypeId.LIST;
    table.add(
        new KernelDescriptor(
            ScalarImplementation.PATH_PACK,
            new KernelMethod("NestedDefinitions", "pathPack"),
            List.of(PhysicalTypeId.ANY),
            struct,
            NullRule.NEVER_NULL,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            VectorCapability.STRUCTURAL,
            8,
            1,
            FunctionOverload.CODEGEN_ABI_VERSION,
            WRITES_PATH,
            "src/expression_evaluator/path_evaluator.cpp",
            List.of()));
    table.add(
        nestedDescriptor(
            ScalarImplementation.PATH_NODES,
            "pathNodes",
            List.of(struct),
            list,
            COPIES_PATH_LIST,
            "src/function/path/nodes_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.PATH_RELS,
            "pathRels",
            List.of(struct),
            list,
            COPIES_PATH_LIST,
            "src/function/path/rels_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.IS_TRAIL,
            "isTrail",
            List.of(struct),
            PhysicalTypeId.BOOL,
            READS_PATH_IDS,
            "src/function/path/semantic_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.IS_ACYCLIC,
            "isAcyclic",
            List.of(struct),
            PhysicalTypeId.BOOL,
            READS_PATH_IDS,
            "src/function/path/semantic_function.cpp"));
    table.add(
        nestedDescriptor(
            ScalarImplementation.PROPERTIES,
            "properties",
            List.of(list, PhysicalTypeId.STRING),
            list,
            COPIES_ELEMENT_FIELD,
            "src/function/path/properties_function.cpp"));
  }

  private static KernelDescriptor nestedDescriptor(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      String unfusableReason,
      String nativeSource) {
    boolean construction =
        implementation == ScalarImplementation.STRUCT_PACK
            || implementation == ScalarImplementation.UNION_VALUE;
    return new KernelDescriptor(
        implementation,
        new KernelMethod("NestedDefinitions", method),
        inputTypes,
        outputType,
        construction ? NullRule.NEVER_NULL : NullRule.PROPAGATE,
        implementation == ScalarImplementation.MAP_CREATION
            ? ErrorBehavior.RUNTIME
            : ErrorBehavior.NEVER,
        SideEffect.NONE,
        VectorCapability.STRUCTURAL,
        8,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        nativeSource,
        List.of());
  }

  private static String elementSuffix(PhysicalTypeId element) {
    return switch (element) {
      case BOOL -> "Bool";
      case INT64 -> "Int64";
      case INT32 -> "Int32";
      case STRING -> "String";
      case INTERNAL_ID -> "InternalId";
      case LIST, ARRAY, STRUCT -> "Nested";
      case INTERVAL -> "Interval";
      case ANY,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          POINTER ->
          throw new IllegalArgumentException("no list element definition for " + element);
    };
  }

  /**
   * A list kernel: structural capability, a propagating null rule except for construction, which
   * keeps null arguments as elements, and a runtime-error behavior for extraction and ranges.
   */
  private static KernelDescriptor listDescriptor(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      String unfusableReason,
      String nativeSource) {
    return listDescriptor(
        implementation,
        method,
        inputTypes,
        outputType,
        implementation == ScalarImplementation.LIST_EXTRACT
            || implementation == ScalarImplementation.RANGE,
        unfusableReason,
        nativeSource);
  }

  private static KernelDescriptor listDescriptor(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      boolean fallible,
      String unfusableReason,
      String nativeSource) {
    boolean construction =
        implementation == ScalarImplementation.LIST_CREATION
            || implementation == ScalarImplementation.ARRAY_VALUE;
    // Version 2 of LIST_CONTAINS: three-valued, null for no match over a null element.
    return new KernelDescriptor(
        implementation,
        new KernelMethod("ListDefinitions", method),
        inputTypes,
        outputType,
        construction ? NullRule.NEVER_NULL : NullRule.PROPAGATE,
        fallible ? ErrorBehavior.RUNTIME : ErrorBehavior.NEVER,
        SideEffect.NONE,
        VectorCapability.STRUCTURAL,
        8,
        implementation == ScalarImplementation.LIST_CONTAINS ? 2 : 1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        nativeSource,
        List.of());
  }

  /**
   * The kernels over one list's own elements ({@code src/function/list}): ordering, deduplication,
   * membership of a second list, extremes, joins, and the sums and products, one descriptor per
   * element type, which a call's result type chooses ({@link #forTypes}).
   */
  private static void elementDescriptors(List<KernelDescriptor> table) {
    PhysicalTypeId list = PhysicalTypeId.LIST;
    PhysicalTypeId string = PhysicalTypeId.STRING;
    String sort = "src/function/list/list_sort_function.cpp";
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_SORT, "sort", List.of(list), list, WRITES_LIST, sort));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_SORT,
            "sortWithOrder",
            List.of(list, string),
            list,
            true,
            WRITES_LIST,
            sort));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_SORT,
            "sortWithOrders",
            List.of(list, string, string),
            list,
            true,
            WRITES_LIST,
            sort));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_REVERSE_SORT,
            "reverseSort",
            List.of(list),
            list,
            WRITES_LIST,
            sort));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_REVERSE_SORT,
            "reverseSortWithNullOrder",
            List.of(list, string),
            list,
            true,
            WRITES_LIST,
            sort));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_DISTINCT,
            "distinct",
            List.of(list),
            list,
            WRITES_LIST,
            "src/function/list/list_distinct_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_UNIQUE,
            "unique",
            List.of(list),
            PhysicalTypeId.INT64,
            READS_ELEMENTS,
            "src/function/list/list_unique_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_ANY_VALUE,
            "anyValue",
            List.of(list),
            PhysicalTypeId.ANY,
            COPIES_ELEMENT,
            "src/function/list/list_any_value_function.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_HAS_ALL,
            "hasAll",
            List.of(list, list),
            PhysicalTypeId.BOOL,
            READS_ELEMENTS,
            "src/function/list/list_has_all.cpp"));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_HAS_ANY,
            "hasAny",
            List.of(list, list),
            PhysicalTypeId.BOOL,
            READS_ELEMENTS,
            "src/function/list/list_has_any.cpp"));
    String aggregates = "src/function/list/list_agg_function.cpp";
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_MIN,
            "min",
            List.of(list),
            PhysicalTypeId.ANY,
            COPIES_ELEMENT,
            aggregates));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_MAX,
            "max",
            List.of(list),
            PhysicalTypeId.ANY,
            COPIES_ELEMENT,
            aggregates));
    table.add(
        listDescriptor(
            ScalarImplementation.LIST_TO_STRING,
            "toText",
            List.of(string, list),
            string,
            true,
            READS_ELEMENTS,
            "src/function/list/list_to_string_function.cpp"));
    for (PhysicalTypeId element : LIST_ARITHMETIC) {
      boolean checked = element != PhysicalTypeId.FLOAT && element != PhysicalTypeId.DOUBLE;
      String suffix = listArithmeticSuffix(element);
      table.add(
          listDescriptor(
              ScalarImplementation.LIST_SUM,
              "sum" + suffix,
              List.of(list),
              element,
              checked,
              READS_ELEMENTS,
              aggregates));
      table.add(
          listDescriptor(
              ScalarImplementation.LIST_PRODUCT,
              "product" + suffix,
              List.of(list),
              element,
              checked,
              READS_ELEMENTS,
              aggregates));
    }
  }

  /** The definition-name suffix of a {@code LIST_SUM} or {@code LIST_PRODUCT} element type. */
  private static String listArithmeticSuffix(PhysicalTypeId element) {
    return LIST_ARITHMETIC_SUFFIXES.get(LIST_ARITHMETIC.indexOf(element));
  }

  /** The {@code ListDefinitions} method of a whole-value comparison. */
  private static String comparisonMethod(ScalarImplementation comparison) {
    return comparisonDefinition(comparison, PhysicalTypeId.BOOL).method().replace("Bool", "");
  }

  /**
   * The update kernels of {@code function.aggregate} for one aggregate and argument type; {@code
   * SUM} can overflow.
   */
  private static KernelDescriptor aggregate(
      ScalarImplementation implementation,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      String nativeFile) {
    return descriptor(
        implementation,
        KernelMethod.NONE,
        inputTypes,
        outputType,
        NullRule.IGNORE_NULLS,
        implementation == ScalarImplementation.SUM ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
        VectorCapability.SCALAR_ONLY,
        1,
        "src/function/aggregate/" + nativeFile + ".cpp");
  }

  private static KernelDescriptor descriptor(
      ScalarImplementation implementation,
      KernelMethod definition,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      NullRule nullRule,
      ErrorBehavior errorBehavior,
      VectorCapability capability,
      int costPerRow,
      String nativeSource) {
    return descriptor(
        implementation,
        definition,
        inputTypes,
        outputType,
        nullRule,
        errorBehavior,
        capability,
        costPerRow,
        1,
        nativeSource);
  }

  private static KernelDescriptor descriptor(
      ScalarImplementation implementation,
      KernelMethod definition,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      NullRule nullRule,
      ErrorBehavior errorBehavior,
      VectorCapability capability,
      int costPerRow,
      int kernelVersion,
      String nativeSource) {
    return new KernelDescriptor(
        implementation,
        definition,
        inputTypes,
        outputType,
        nullRule,
        errorBehavior,
        SideEffect.NONE,
        capability,
        costPerRow,
        kernelVersion,
        FunctionOverload.CODEGEN_ABI_VERSION,
        "",
        nativeSource,
        List.of());
  }

  /**
   * The checked {@code INT64} arithmetic of native {@code vector_arithmetic_functions.cpp}: binary
   * {@code + - * / %} and {@code NEGATE}. Out-of-range results fail as {@code OVERFLOW}; division
   * and modulo also fail on a zero divisor, a native {@code RuntimeException}.
   */
  /**
   * The numeric functions: {@code ABS}, {@code FLOOR} and {@code CEIL} over every integer width,
   * the 128-bit types and the floating types, {@code SIGN}, the {@code DOUBLE} functions, {@code
   * FACTORIAL} and the {@code INT64} bitwise operators in {@code MathDefinitions}, and decimal
   * {@code FLOOR} and {@code CEIL} in {@code DecimalDefinitions}. Signed {@code ABS} and {@code
   * FACTORIAL} are fallible; the rest never fail.
   */
  private static void mathDescriptors(List<KernelDescriptor> table) {
    String source = "src/include/function/arithmetic/arithmetic_functions.h";
    List<PhysicalTypeId> numeric = new ArrayList<>(INTEGER_WIDTHS);
    numeric.addAll(FLOATING);
    for (PhysicalTypeId type : numeric) {
      String suffix = numericSuffix(type);
      boolean signedInteger =
          type == PhysicalTypeId.INT64
              || type == PhysicalTypeId.INT32
              || type == PhysicalTypeId.INT16
              || type == PhysicalTypeId.INT8;
      table.add(
          math(
              ScalarImplementation.ABS,
              "abs" + suffix,
              List.of(type),
              type,
              signedInteger ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
              "src/function/arithmetic/abs.cpp"));
      table.add(math(ScalarImplementation.FLOOR, "floor" + suffix, List.of(type), type, source));
      table.add(math(ScalarImplementation.CEIL, "ceil" + suffix, List.of(type), type, source));
    }
    for (PhysicalTypeId type : WIDE) {
      String suffix = wideSuffix(type);
      table.add(
          math(
              ScalarImplementation.ABS,
              "abs" + suffix,
              List.of(type),
              type,
              type == PhysicalTypeId.INT128 ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
              "src/function/arithmetic/abs.cpp"));
      table.add(math(ScalarImplementation.FLOOR, "floor" + suffix, List.of(type), type, source));
      table.add(math(ScalarImplementation.CEIL, "ceil" + suffix, List.of(type), type, source));
    }
    // Decimal FLOOR and CEIL divide by 10^s of the operand's scale and keep its width.
    for (PhysicalTypeId width : DECIMAL_WIDTHS) {
      for (ScalarImplementation rounding :
          List.of(ScalarImplementation.DECIMAL_FLOOR, ScalarImplementation.DECIMAL_CEIL)) {
        table.add(
            decimalDescriptor(
                rounding,
                (rounding == ScalarImplementation.DECIMAL_FLOOR ? "floor" : "ceil")
                    + decimalSuffix(width),
                List.of(width),
                width,
                ErrorBehavior.NEVER,
                dividingFactor(width == PhysicalTypeId.INT128),
                "src/function/vector_arithmetic_functions.cpp"));
      }
    }
    for (PhysicalTypeId type :
        List.of(PhysicalTypeId.INT64, PhysicalTypeId.DOUBLE, PhysicalTypeId.FLOAT)) {
      table.add(
          math(
              ScalarImplementation.SIGN,
              "sign" + numericSuffix(type),
              List.of(type),
              PhysicalTypeId.INT64,
              source));
    }
    record Unary(ScalarImplementation implementation, String method) {}
    List<Unary> unary =
        List.of(
            new Unary(ScalarImplementation.SQRT, "sqrtDouble"),
            new Unary(ScalarImplementation.CBRT, "cbrtDouble"),
            new Unary(ScalarImplementation.LN, "lnDouble"),
            new Unary(ScalarImplementation.LOG10, "log10Double"),
            new Unary(ScalarImplementation.LOG2, "log2Double"),
            new Unary(ScalarImplementation.SIN, "sinDouble"),
            new Unary(ScalarImplementation.COS, "cosDouble"),
            new Unary(ScalarImplementation.TAN, "tanDouble"),
            new Unary(ScalarImplementation.COT, "cotDouble"),
            new Unary(ScalarImplementation.ASIN, "asinDouble"),
            new Unary(ScalarImplementation.ACOS, "acosDouble"),
            new Unary(ScalarImplementation.ATAN, "atanDouble"),
            new Unary(ScalarImplementation.DEGREES, "degreesDouble"),
            new Unary(ScalarImplementation.RADIANS, "radiansDouble"),
            new Unary(ScalarImplementation.EVEN, "evenDouble"),
            new Unary(ScalarImplementation.GAMMA, "gammaDouble"),
            new Unary(ScalarImplementation.LGAMMA, "lgammaDouble"));
    for (Unary function : unary) {
      table.add(
          math(
              function.implementation(),
              function.method(),
              List.of(PhysicalTypeId.DOUBLE),
              PhysicalTypeId.DOUBLE,
              source));
    }
    // PI() has no operand: the binder folds every call, and a fused node needs a row domain.
    table.add(
        new KernelDescriptor(
            ScalarImplementation.PI,
            new KernelMethod("MathDefinitions", "piDouble"),
            List.of(),
            PhysicalTypeId.DOUBLE,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            VectorCapability.SCALAR_ONLY,
            1,
            1,
            FunctionOverload.CODEGEN_ABI_VERSION,
            "has no operand, so no row domain; the binder folds every call to a constant",
            source,
            List.of()));
    // Version 2: two NaN operands give the right one's NaN, as glibc's atan2 does.
    table.add(
        descriptor(
            ScalarImplementation.ATAN2,
            new KernelMethod("MathDefinitions", "atan2Double"),
            List.of(PhysicalTypeId.DOUBLE, PhysicalTypeId.DOUBLE),
            PhysicalTypeId.DOUBLE,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.SCALAR_ONLY,
            2,
            2,
            source));
    table.add(
        math(
            ScalarImplementation.ROUND,
            "roundDouble",
            List.of(PhysicalTypeId.DOUBLE, PhysicalTypeId.INT64),
            PhysicalTypeId.DOUBLE,
            source));
    table.add(
        math(
            ScalarImplementation.FACTORIAL,
            "factorialInt64",
            List.of(PhysicalTypeId.INT64),
            PhysicalTypeId.INT64,
            ErrorBehavior.OVERFLOW,
            source));
    record Bitwise(ScalarImplementation implementation, String method) {}
    for (Bitwise bitwise :
        List.of(
            new Bitwise(ScalarImplementation.BITWISE_AND, "bitwiseAndInt64"),
            new Bitwise(ScalarImplementation.BITWISE_OR, "bitwiseOrInt64"),
            new Bitwise(ScalarImplementation.BITWISE_XOR, "bitwiseXorInt64"),
            new Bitwise(ScalarImplementation.BITSHIFT_LEFT, "bitshiftLeftInt64"),
            new Bitwise(ScalarImplementation.BITSHIFT_RIGHT, "bitshiftRightInt64"))) {
      table.add(
          math(
              bitwise.implementation(),
              bitwise.method(),
              List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64),
              PhysicalTypeId.INT64,
              source));
    }
    // Boolean XOR under propagation is BOOL inequality: it reuses that comparison definition.
    table.add(
        descriptor(
            ScalarImplementation.XOR,
            new KernelMethod("ComparisonDefinitions", "notEqualsBool"),
            List.of(PhysicalTypeId.BOOL, PhysicalTypeId.BOOL),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/function/boolean/vector_boolean_functions.cpp"));
  }

  /** An infallible {@code MathDefinitions} kernel. */
  private static KernelDescriptor math(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      String source) {
    return math(implementation, method, inputs, output, ErrorBehavior.NEVER, source);
  }

  private static KernelDescriptor math(
      ScalarImplementation implementation,
      String method,
      List<PhysicalTypeId> inputs,
      PhysicalTypeId output,
      ErrorBehavior errors,
      String source) {
    return descriptor(
        implementation,
        new KernelMethod("MathDefinitions", method),
        inputs,
        output,
        NullRule.PROPAGATE,
        errors,
        VectorCapability.SCALAR_ONLY,
        errors == ErrorBehavior.NEVER ? 2 : 3,
        source);
  }

  private static void arithmeticDescriptors(List<KernelDescriptor> table) {
    record Arithmetic(ScalarImplementation implementation, String method, String source) {}
    for (Arithmetic arithmetic :
        List.of(
            new Arithmetic(ScalarImplementation.ADD, "add", "src/function/arithmetic/add.cpp"),
            new Arithmetic(
                ScalarImplementation.SUBTRACT, "subtract", "src/function/arithmetic/subtract.cpp"),
            new Arithmetic(
                ScalarImplementation.MULTIPLY, "multiply", "src/function/arithmetic/multiply.cpp"),
            new Arithmetic(
                ScalarImplementation.DIVIDE, "divide", "src/function/arithmetic/divide.cpp"),
            new Arithmetic(
                ScalarImplementation.MODULO, "modulo", "src/function/arithmetic/modulo.cpp"))) {
      boolean divides =
          arithmetic.implementation() == ScalarImplementation.DIVIDE
              || arithmetic.implementation() == ScalarImplementation.MODULO;
      table.add(
          descriptor(
              arithmetic.implementation(),
              new KernelMethod("ArithmeticDefinitions", arithmetic.method()),
              List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64),
              PhysicalTypeId.INT64,
              NullRule.PROPAGATE,
              divides ? ErrorBehavior.RUNTIME : ErrorBehavior.OVERFLOW,
              VectorCapability.PRIMITIVE_LANES,
              1,
              arithmetic.source()));
    }
    table.add(
        descriptor(
            ScalarImplementation.NEGATE,
            new KernelMethod("ArithmeticDefinitions", "negate"),
            List.of(PhysicalTypeId.INT64),
            PhysicalTypeId.INT64,
            NullRule.PROPAGATE,
            ErrorBehavior.OVERFLOW,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/function/arithmetic/negate.cpp"));
  }

  private static boolean unsignedWidth(PhysicalTypeId type) {
    return type == PhysicalTypeId.UINT64
        || type == PhysicalTypeId.UINT32
        || type == PhysicalTypeId.UINT16
        || type == PhysicalTypeId.UINT8;
  }

  /**
   * The checked arithmetic of every integer width other than {@code INT64}, over the width's own
   * definitions. Unsigned negation fails for every non-zero operand (version 2).
   */
  private static void integerArithmeticDescriptors(List<KernelDescriptor> table) {
    record Arithmetic(ScalarImplementation implementation, String method, String source) {}
    List<Arithmetic> binary =
        List.of(
            new Arithmetic(ScalarImplementation.ADD, "add", "src/function/arithmetic/add.cpp"),
            new Arithmetic(
                ScalarImplementation.SUBTRACT, "subtract", "src/function/arithmetic/subtract.cpp"),
            new Arithmetic(
                ScalarImplementation.MULTIPLY, "multiply", "src/function/arithmetic/multiply.cpp"),
            new Arithmetic(
                ScalarImplementation.DIVIDE, "divide", "src/function/arithmetic/divide.cpp"),
            new Arithmetic(
                ScalarImplementation.MODULO, "modulo", "src/function/arithmetic/modulo.cpp"));
    for (PhysicalTypeId type : INTEGER_WIDTHS) {
      if (type == PhysicalTypeId.INT64) {
        continue;
      }
      String suffix = integerSuffix(type);
      for (Arithmetic arithmetic : binary) {
        boolean divides =
            arithmetic.implementation() == ScalarImplementation.DIVIDE
                || arithmetic.implementation() == ScalarImplementation.MODULO;
        table.add(
            descriptor(
                arithmetic.implementation(),
                new KernelMethod("ArithmeticDefinitions", arithmetic.method() + suffix),
                List.of(type, type),
                type,
                NullRule.PROPAGATE,
                divides ? ErrorBehavior.RUNTIME : ErrorBehavior.OVERFLOW,
                VectorCapability.PRIMITIVE_LANES,
                1,
                arithmetic.source()));
      }
      table.add(
          descriptor(
              ScalarImplementation.NEGATE,
              new KernelMethod("ArithmeticDefinitions", "negate" + suffix),
              List.of(type),
              type,
              NullRule.PROPAGATE,
              ErrorBehavior.OVERFLOW,
              VectorCapability.PRIMITIVE_LANES,
              1,
              unsignedWidth(type) ? 2 : 1,
              "src/function/arithmetic/negate.cpp"));
    }
  }

  /**
   * The casts between integer widths: one descriptor per source and target width, the target's cast
   * implementation over the source's physical type. A narrowing cast fails as {@code OVERFLOW}. A
   * same-width descriptor is the identity of {@code TO_<T>} over a {@code T} argument, and of the
   * cast between {@code SERIAL} and {@code INT64}.
   */
  private static void castDescriptors(List<KernelDescriptor> table) {
    for (PhysicalTypeId target : INTEGER_WIDTHS) {
      ScalarImplementation implementation = castImplementation(target);
      for (PhysicalTypeId source : INTEGER_WIDTHS) {
        table.add(
            descriptor(
                implementation,
                new KernelMethod(
                    "CastDefinitions",
                    "cast" + integerSuffix(source) + "To" + integerSuffix(target)),
                List.of(source),
                target,
                NullRule.PROPAGATE,
                narrows(source, target) ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
                VectorCapability.PRIMITIVE_LANES,
                1,
                "src/include/function/cast/functions/cast_functions.h"));
      }
    }
  }

  /** Whether some value of the {@code source} width is outside the {@code target} width. */
  private static boolean narrows(PhysicalTypeId source, PhysicalTypeId target) {
    if (source == target) {
      return false;
    }
    if (unsignedWidth(source) == unsignedWidth(target)) {
      return source.width() > target.width();
    }
    // Signed to unsigned loses the negatives; unsigned to signed needs a strictly wider target.
    return unsignedWidth(target) || source.width() >= target.width();
  }

  private static ScalarImplementation castImplementation(PhysicalTypeId target) {
    return switch (target) {
      case INT64 -> ScalarImplementation.CAST_TO_INT64;
      case INT32 -> ScalarImplementation.CAST_TO_INT32;
      case INT16 -> ScalarImplementation.CAST_TO_INT16;
      case INT8 -> ScalarImplementation.CAST_TO_INT8;
      case UINT64 -> ScalarImplementation.CAST_TO_UINT64;
      case UINT32 -> ScalarImplementation.CAST_TO_UINT32;
      case UINT16 -> ScalarImplementation.CAST_TO_UINT16;
      case UINT8 -> ScalarImplementation.CAST_TO_UINT8;
      case ANY,
          BOOL,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalArgumentException(target + " is not an integer width");
    };
  }

  /** The definition-name suffix of an integer width. */
  private static String integerSuffix(PhysicalTypeId type) {
    return switch (type) {
      case INT64 -> "Int64";
      case INT32 -> "Int32";
      case INT16 -> "Int16";
      case INT8 -> "Int8";
      case UINT64 -> "UInt64";
      case UINT32 -> "UInt32";
      case UINT16 -> "UInt16";
      case UINT8 -> "UInt8";
      case ANY,
          BOOL,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalArgumentException(type + " is not an integer width");
    };
  }

  /** The definition-name prefix of a comparison: {@code equals}, ..., {@code greaterThanEquals}. */
  private static String comparisonName(ScalarImplementation comparison) {
    return switch (comparison) {
      case EQUALS -> "equals";
      case NOT_EQUALS -> "notEquals";
      case LESS_THAN -> "lessThan";
      case LESS_THAN_EQUALS -> "lessThanEquals";
      case GREATER_THAN -> "greaterThan";
      case GREATER_THAN_EQUALS -> "greaterThanEquals";
      case UNIMPLEMENTED,
          PLUGIN,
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
          throw new IllegalArgumentException(comparison + " is not a comparison");
    };
  }

  /** The definition method name of a comparison over one physical type. */
  private static KernelMethod comparisonDefinition(
      ScalarImplementation comparison, PhysicalTypeId type) {
    String op = comparisonName(comparison);
    String suffix =
        switch (type) {
          case BOOL -> "Bool";
          case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8 -> integerSuffix(type);
          case STRING -> "String";
          case INTERNAL_ID -> "InternalId";
          case DOUBLE, FLOAT -> floatingSuffix(type);
          case INT128, UINT128 -> wideSuffix(type);
          case INTERVAL -> "Interval";
          case ANY, ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, LIST, ARRAY, STRUCT, POINTER ->
              throw new IllegalArgumentException("no comparison definition for " + type);
        };
    if (type == PhysicalTypeId.INT128 || type == PhysicalTypeId.UINT128) {
      // Equality is one definition for both 128-bit types.
      boolean equality =
          comparison == ScalarImplementation.EQUALS
              || comparison == ScalarImplementation.NOT_EQUALS;
      return new KernelMethod("Int128Definitions", op + (equality ? "Int128" : suffix));
    }
    if (type == PhysicalTypeId.INTERVAL) {
      return new KernelMethod("IntervalDefinitions", op + suffix);
    }
    return new KernelMethod("ComparisonDefinitions", op + suffix);
  }
}
