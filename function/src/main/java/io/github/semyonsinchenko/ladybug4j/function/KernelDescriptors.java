package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The fixed table of every implemented kernel's {@link KernelDescriptor}, built once at class
 * initialization: the six comparisons over {@code BOOL}, {@code INT64}, {@code DATE} ({@code
 * INT32}), {@code STRING}, and {@code INTERNAL_ID}; {@code AND}; {@code IS_NOT_NULL}; {@code
 * CONTAINS}; string-to-date conversion; and the aggregate inputs of {@code COUNT} and {@code
 * COUNT_STAR}, {@code SUM} and {@code AVG} over {@code INT64}, and {@code MIN} and {@code MAX} over
 * {@code BOOL}, {@code INT64}, {@code DATE} ({@code INT32}), and {@code STRING}.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}); safe to share.
 */
public final class KernelDescriptors {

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
    listDescriptors(table, comparisons);
    for (PhysicalTypeId type : comparedTypes) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
    }
    for (PhysicalTypeId type : List.of(PhysicalTypeId.LIST, PhysicalTypeId.ARRAY)) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
    }
    table.add(aggregate(ScalarImplementation.COUNT, List.of(), PhysicalTypeId.INT64, "count_star"));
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
    return List.copyOf(table);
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
            array);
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

  private static String elementSuffix(PhysicalTypeId element) {
    return switch (element) {
      case BOOL -> "Bool";
      case INT64 -> "Int64";
      case INT32 -> "Int32";
      case STRING -> "String";
      case INTERNAL_ID -> "InternalId";
      case LIST, ARRAY -> "Nested";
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
          STRUCT,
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
              throw new IllegalArgumentException(comparison + " is not a comparison");
        };
    String suffix =
        switch (type) {
          case BOOL -> "Bool";
          case INT64 -> "Int64";
          case INT32 -> "Int32";
          case STRING -> "String";
          case INTERNAL_ID -> "InternalId";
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
              LIST,
              ARRAY,
              STRUCT,
              POINTER ->
              throw new IllegalArgumentException("no comparison definition for " + type);
        };
    return new KernelMethod("ComparisonDefinitions", op + suffix);
  }
}
