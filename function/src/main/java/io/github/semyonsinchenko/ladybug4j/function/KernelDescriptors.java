package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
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
 * {@code MAX} over {@code BOOL}, {@code INT64}, {@code DATE} ({@code INT32}), and {@code STRING}.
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

  /** The widths change 121 adds to the original {@code INT64} and {@code INT32} kernels. */
  private static final List<PhysicalTypeId> NARROW_AND_UNSIGNED =
      List.of(
          PhysicalTypeId.INT16,
          PhysicalTypeId.INT8,
          PhysicalTypeId.UINT64,
          PhysicalTypeId.UINT32,
          PhysicalTypeId.UINT16,
          PhysicalTypeId.UINT8);

  /** The widths whose ranges change 121 adds next to the original {@code INT64} range. */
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
      ScalarImplementation implementation, List<PhysicalTypeId> inputTypes) {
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
   * counts its internal ID, as native {@code CountFunction::paramRewriteFunc} rewrites it.
   */
  public static Optional<KernelDescriptor> forOverload(FunctionOverload overload) {
    List<PhysicalTypeId> types = new ArrayList<>();
    for (LogicalTypeId parameter : overload.parameterTypes()) {
      boolean countedById =
          overload.scalarImplementation() == ScalarImplementation.COUNT
              && (parameter == LogicalTypeId.NODE || parameter == LogicalTypeId.REL);
      types.add(countedById ? PhysicalTypeId.INTERNAL_ID : parameter.physicalType());
    }
    return lookup(overload.scalarImplementation(), types);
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
    // The integer widths of change 121 follow the original compared types, so earlier descriptors
    // keep their table positions.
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
    // Change 121: a signed width sums to INT128; an unsigned one's UINT128 sum is not a query type.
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
    return List.copyOf(table);
  }

  /**
   * The {@code FLOAT} and {@code DOUBLE} kernels of change 122, after every earlier descriptor: the
   * six comparisons, the unchecked arithmetic and {@code ^}, the casts between integer and floating
   * types, and the aggregate inputs. A float to integer cast fails as {@code OVERFLOW}.
   */
  private static void floatingDescriptors(
      List<KernelDescriptor> table, List<ScalarImplementation> comparisons) {
    for (ScalarImplementation comparison : comparisons) {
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
   * The list and array kernels of change 109 ({@code src/function/list}, {@code
   * src/function/array}): one descriptor per overload and physical element type, each naming one
   * {@code ListDefinitions} method and the reason the fused stage ABI cannot inline it. List
   * operands are {@code LIST} or {@code ARRAY}; an element operand a list receives whole is {@code
   * ANY}. The lambda functions run through the list lambda evaluator and name no definition.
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
                  : "src/function/list/list_filter.cpp"));
    }
    // The quantifiers count true predicates in the lambda's element domain; ListDefinitions holds
    // their one definition each, which the list lambda evaluator applies per list.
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
              1,
              FunctionOverload.CODEGEN_ABI_VERSION,
              SWITCHES_DOMAIN,
              quantifier[1]));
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
   * The struct, map and union kernels of change 112 ({@code src/function/struct}, {@code
   * src/function/map}, {@code src/function/union}): one descriptor per overload and physical key
   * type, each naming one {@code NestedDefinitions} method and the reason the fused stage ABI
   * cannot inline it. A {@code UNION}'s physical type is {@code STRUCT} and a {@code MAP}'s is
   * {@code LIST}, so map size and map comparisons are the list kernels; struct and union
   * comparisons compose native {@code Equals} and {@code GreaterThan}.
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
            "src/function/pattern/label_function.cpp"));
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
            "src/expression_evaluator/pattern_evaluator.cpp"));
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
   * The path functions of change 114 ({@code src/function/path}): the {@code NODES} and {@code
   * RELS} struct extracts, {@code IS_TRAIL} and {@code IS_ACYCLIC}, and the two-argument {@code
   * PROPERTIES}, each naming one {@code NestedDefinitions} method.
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
            "src/expression_evaluator/path_evaluator.cpp"));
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
        nativeSource);
  }

  private static String elementSuffix(PhysicalTypeId element) {
    return switch (element) {
      case BOOL -> "Bool";
      case INT64 -> "Int64";
      case INT32 -> "Int32";
      case STRING -> "String";
      case INTERNAL_ID -> "InternalId";
      case LIST, ARRAY, STRUCT -> "Nested";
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
          INTERVAL,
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
    boolean construction =
        implementation == ScalarImplementation.LIST_CREATION
            || implementation == ScalarImplementation.ARRAY_VALUE;
    boolean fallible =
        implementation == ScalarImplementation.LIST_EXTRACT
            || implementation == ScalarImplementation.RANGE;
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
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        unfusableReason,
        nativeSource);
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
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        "",
        nativeSource);
  }

  /**
   * The checked {@code INT64} arithmetic of native {@code vector_arithmetic_functions.cpp}: binary
   * {@code + - * / %} and {@code NEGATE}. Out-of-range results fail as {@code OVERFLOW}; division
   * and modulo also fail on a zero divisor, a native {@code RuntimeException}.
   */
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
   * The checked arithmetic of every integer width other than {@code INT64} (change 121), over the
   * width's own definitions. Unsigned negation wraps, so it never fails.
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
              unsignedWidth(type) ? ErrorBehavior.NEVER : ErrorBehavior.OVERFLOW,
              VectorCapability.PRIMITIVE_LANES,
              1,
              "src/function/arithmetic/negate.cpp"));
    }
  }

  /**
   * The casts between integer widths (change 121): one descriptor per source and target width, the
   * target's cast implementation over the source's physical type. A narrowing cast fails as {@code
   * OVERFLOW}. A same-width descriptor is the identity of {@code TO_<T>} over a {@code T} argument,
   * and of the cast between {@code SERIAL} and {@code INT64}.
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

  /** The definition method name of a comparison over one physical type. */
  private static KernelMethod comparisonDefinition(
      ScalarImplementation comparison, PhysicalTypeId type) {
    String op =
        switch (comparison) {
          case EQUALS -> "equals";
          case NOT_EQUALS -> "notEquals";
          case LESS_THAN -> "lessThan";
          case LESS_THAN_EQUALS -> "lessThanEquals";
          case GREATER_THAN -> "greaterThan";
          case GREATER_THAN_EQUALS -> "greaterThanEquals";
          case UNIMPLEMENTED,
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
              CAST_TO_DOUBLE,
              CAST_TO_FLOAT,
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
              PROPERTIES ->
              throw new IllegalArgumentException(comparison + " is not a comparison");
        };
    String suffix =
        switch (type) {
          case BOOL -> "Bool";
          case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8 -> integerSuffix(type);
          case STRING -> "String";
          case INTERNAL_ID -> "InternalId";
          case DOUBLE, FLOAT -> floatingSuffix(type);
          case ANY,
              INT128,
              INTERVAL,
              ALP_EXCEPTION_FLOAT,
              ALP_EXCEPTION_DOUBLE,
              UINT128,
              JSON,
              LIST,
              ARRAY,
              STRUCT,
              POINTER ->
              throw new IllegalArgumentException("no comparison definition for " + type);
        };
    return new KernelMethod("ComparisonDefinitions", op + suffix);
  }
}
