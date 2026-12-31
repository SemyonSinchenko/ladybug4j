package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.NestedFields;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArgumentAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NestedComparator;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NestedDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StringDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StructWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.UnionWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The row reference evaluator's list, struct, map and union functions: each call wraps its argument
 * values in one-row vectors and calls the same per-value {@link ListDefinitions} or {@link
 * NestedDefinitions} method the generated batch kernels call, at row 0, with its own null and row
 * handling, then reads the one-row result back. A struct value is a {@link
 * NestedTestValues.Struct}, a union a {@link NestedTestValues.Union}, and a map a list of key-value
 * structs. It is test infrastructure; it allocates freely and is never an execution path.
 */
final class ListReference {

  private ListReference() {}

  /**
   * Whether {@code function} is evaluated here: a nested function, a nested comparison, or a string
   * function, which writes its value through a {@link ValueWriter} as well.
   */
  static boolean handles(ScalarFunctionExpression function) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    if (implementation.isList() || implementation.isNested() || implementation.isText()) {
      return true;
    }
    return !function.children().isEmpty() && isNested(function.children().getFirst().type());
  }

  private static boolean isNested(LogicalType type) {
    LogicalTypeId id = type.id();
    return id == LogicalTypeId.LIST
        || id == LogicalTypeId.ARRAY
        || id == LogicalTypeId.STRUCT
        || id == LogicalTypeId.MAP
        || id == LogicalTypeId.UNION;
  }

  /** Whether a comparison's operands are structs or unions, compared by the nested definitions. */
  private static boolean isStructLike(LogicalType type) {
    return type.id() == LogicalTypeId.STRUCT || type.id() == LogicalTypeId.UNION;
  }

  /** The value of {@code function} over its children's {@code arguments}, in reference form. */
  static Object evaluate(ScalarFunctionExpression function, List<Object> arguments) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    if (implementation != ScalarImplementation.LIST_CREATION
        && implementation != ScalarImplementation.ARRAY_VALUE
        && implementation != ScalarImplementation.STRUCT_PACK
        && implementation != ScalarImplementation.UNION_VALUE
        && implementation != ScalarImplementation.PROPERTIES_PACK
        && arguments.contains(null)) {
      return null;
    }
    // The one-argument PROPERTIES reads only the nullness of its first operand, a node's or
    // relationship's internal ID or the value itself, so a valid one stands in as a BOOL.
    boolean properties = implementation == ScalarImplementation.PROPERTIES_PACK;
    if (properties && arguments.getFirst() == null) {
      return null;
    }
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("list reference", ScopeRole.QUERY);
    DataChunk chunk = DataChunk.create(1, governor, scope);
    List<AutoCloseable> owned = new ArrayList<>();
    try {
      chunk.selectAll(1);
      List<ValueAccess> accesses = new ArrayList<>();
      for (int i = 0; i < arguments.size(); i++) {
        boolean stand = properties && i == 0;
        LogicalType type = stand ? LogicalType.BOOL : function.children().get(i).type();
        ValueVector vector =
            NestedTestValues.vector(
                type.id() == LogicalTypeId.ANY ? LogicalType.BOOL : type,
                java.util.Collections.singletonList(
                    stand ? Boolean.TRUE : toVector(arguments.get(i))),
                chunk.state(),
                governor,
                scope);
        vector.setBaseAndCount(0, 1);
        owned.add(vector);
        // An untyped NULL argument is a Boolean-layout null, as the literal evaluator builds it.
        ValueAccess access =
            new ValueAccess(
                type.id() == LogicalTypeId.ANY
                    ? VectorLayout.booleanLayout(true)
                    : NestedVectors.layoutOf(type));
        access.bind(vector.view());
        accesses.add(access);
      }
      LogicalType result = function.type();
      VectorLayout layout = NestedVectors.layoutOf(result);
      ValueVector out = ValueVector.allocate(layout, 1, chunk.state(), governor, scope, 0);
      owned.add(out);
      out.resetForReuse();
      out.setBaseAndCount(0, 1);
      ErrorSink errors = new ErrorSink();
      Object scalar =
          call(function, implementation, accesses, arguments, out, governor, errors, owned);
      if (scalar instanceof RuntimeException failure) {
        throw failure;
      }
      if (scalar != OUTPUT) {
        return scalar;
      }
      return fromVector(NestedTestValues.read(out.view(), 0), result);
    } finally {
      for (int i = owned.size() - 1; i >= 0; i--) {
        try {
          owned.get(i).close();
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }
      chunk.close();
      scope.close();
      governor.close();
    }
  }

  /** Marks a call that wrote its value into the output vector. */
  private static final Object OUTPUT = new Object();

  private static Object call(
      ScalarFunctionExpression function,
      ScalarImplementation implementation,
      List<ValueAccess> a,
      List<Object> arguments,
      ValueVector out,
      MemoryGovernor governor,
      ErrorSink errors,
      List<AutoCloseable> owned) {
    switch (implementation) {
      case LIST_CREATION, ARRAY_VALUE -> {
        ArgumentAccess access = new ArgumentAccess(a.toArray(new ValueAccess[0]));
        for (int i = 0; i < a.size(); i++) {
          access.mapRows(i, false, 0);
        }
        ListWriter writer = writer(out, governor, owned);
        ListDefinitions.create(access, writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case LIST_SIZE -> {
        return ListDefinitions.size(a.get(0), 0);
      }
      case LIST_EXTRACT -> {
        ValueWriter writer = new ValueWriter(out.layout(), 1, governor);
        owned.add(writer);
        writer.bind(out);
        long index = (Long) arguments.get(1);
        boolean valid = ListDefinitions.extract(a.get(0), 0, index, writer, 0, errors);
        if (errors.takeFailure()) {
          return ListDefinitions.extractFailure(a.get(0), 0, index, writer, 0);
        }
        if (!valid) {
          writer.setNull(0);
        }
        writer.finish();
        return OUTPUT;
      }
      case LIST_SLICE -> {
        ListWriter writer = writer(out, governor, owned);
        ListDefinitions.slice(
            a.get(0), 0, (Long) arguments.get(1), (Long) arguments.get(2), writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case LIST_CONCAT -> {
        ListWriter writer = writer(out, governor, owned);
        ListDefinitions.concat(a.get(0), 0, a.get(1), 0, writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case LIST_APPEND, LIST_PREPEND -> {
        ListWriter writer = writer(out, governor, owned);
        if (implementation == ScalarImplementation.LIST_APPEND) {
          ListDefinitions.append(a.get(0), 0, a.get(1), 0, writer, 0);
        } else {
          ListDefinitions.prepend(a.get(0), 0, a.get(1), 0, writer, 0);
        }
        writer.finish();
        return OUTPUT;
      }
      case LIST_REVERSE -> {
        ListWriter writer = writer(out, governor, owned);
        ListDefinitions.reverse(a.get(0), 0, writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case RANGE -> {
        ListWriter writer = writer(out, governor, owned);
        long start = (Long) arguments.get(0);
        long end = (Long) arguments.get(1);
        boolean twoArguments = arguments.size() == 2;
        if (twoArguments) {
          ListDefinitions.range(start, end, writer, 0, errors);
        } else {
          ListDefinitions.rangeWithStep(start, end, (Long) arguments.get(2), writer, 0, errors);
        }
        if (errors.takeFailure()) {
          return twoArguments
              ? ListDefinitions.rangeFailure(start, end, writer, 0)
              : ListDefinitions.rangeWithStepFailure(
                  start, end, (Long) arguments.get(2), writer, 0);
        }
        writer.finish();
        return OUTPUT;
      }
      case LIST_CONTAINS, LIST_POSITION -> {
        boolean contains = implementation == ScalarImplementation.LIST_CONTAINS;
        LogicalType listType = function.children().get(0).type();
        LogicalType elementType = function.children().get(1).type();
        Object value = arguments.get(1);
        long position;
        if (!CastRules.elementType(listType).equals(elementType)) {
          position = ListDefinitions.positionOfOtherType(a.get(0), 0, a.get(1), 0);
        } else {
          position =
              switch (value) {
                case Boolean b -> ListDefinitions.positionBool(a.get(0), 0, b);
                case Long l -> ListDefinitions.positionInt64(a.get(0), 0, l);
                case RowReferenceEvaluator.Date d ->
                    ListDefinitions.positionInt32(a.get(0), 0, d.days());
                case RowReferenceEvaluator.Str s -> {
                  byte[] bytes = s.bytes();
                  yield ListDefinitions.positionString(
                      a.get(0), 0, MemorySegment.ofArray(bytes), 0, bytes.length);
                }
                case InternalId id ->
                    ListDefinitions.positionInternalId(a.get(0), 0, id.tableId(), id.offset());
                case RowReferenceEvaluator.Interval interval ->
                    IntervalReference.position((List<?>) arguments.get(0), interval);
                case List<?> ignored -> {
                  NestedComparator comparator =
                      new NestedComparator(KeyShape.of(elementType), governor);
                  owned.add(comparator);
                  yield ListDefinitions.positionNested(a.get(0), 0, a.get(1), 0, comparator);
                }
                case NestedTestValues.Struct ignored -> {
                  NestedComparator comparator =
                      new NestedComparator(KeyShape.of(elementType), governor);
                  owned.add(comparator);
                  yield ListDefinitions.positionNested(a.get(0), 0, a.get(1), 0, comparator);
                }
                case NestedTestValues.Union ignored -> {
                  NestedComparator comparator =
                      new NestedComparator(KeyShape.of(elementType), governor);
                  owned.add(comparator);
                  yield ListDefinitions.positionNested(a.get(0), 0, a.get(1), 0, comparator);
                }
                default -> throw new AssertionError("element " + value);
              };
        }
        if (!contains) {
          return position;
        }
        // Three-valued membership: no match over a list with a null element is null.
        return position == 0 && ((List<?>) arguments.get(0)).contains(null)
            ? null
            : (Object) (position != 0);
      }
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS -> {
        LogicalType leftType = function.children().get(0).type();
        LogicalType rightType = function.children().get(1).type();
        if (isStructLike(leftType)) {
          boolean namesDiffer = !leftType.equals(rightType);
          if (namesDiffer) {
            a.get(1).compareAs(NestedVectors.layoutOf(leftType));
            a.get(1).bind(a.get(1).view());
          }
          NestedComparator comparator =
              new NestedComparator(KeyShape.of(leftType), namesDiffer, governor);
          owned.add(comparator);
          ValueAccess left = a.get(0);
          ValueAccess right = a.get(1);
          return switch (implementation) {
            case EQUALS -> NestedDefinitions.equals(left, 0, right, 0, comparator);
            case NOT_EQUALS -> NestedDefinitions.notEquals(left, 0, right, 0, comparator);
            case LESS_THAN -> NestedDefinitions.lessThan(left, 0, right, 0, comparator);
            case LESS_THAN_EQUALS ->
                NestedDefinitions.lessThanEquals(left, 0, right, 0, comparator);
            case GREATER_THAN -> NestedDefinitions.greaterThan(left, 0, right, 0, comparator);
            default -> NestedDefinitions.greaterThanEquals(left, 0, right, 0, comparator);
          };
        }
        NestedComparator comparator = new NestedComparator(KeyShape.of(leftType), governor);
        owned.add(comparator);
        ValueAccess left = a.get(0);
        ValueAccess right = a.get(1);
        return switch (implementation) {
          case EQUALS -> ListDefinitions.equals(left, 0, right, 0, comparator);
          case NOT_EQUALS -> ListDefinitions.notEquals(left, 0, right, 0, comparator);
          case LESS_THAN -> ListDefinitions.lessThan(left, 0, right, 0, comparator);
          case LESS_THAN_EQUALS -> ListDefinitions.lessThanEquals(left, 0, right, 0, comparator);
          case GREATER_THAN -> ListDefinitions.greaterThan(left, 0, right, 0, comparator);
          default -> ListDefinitions.greaterThanEquals(left, 0, right, 0, comparator);
        };
      }
      case STRUCT_PACK -> {
        ArgumentAccess access = new ArgumentAccess(a.toArray(new ValueAccess[0]));
        for (int i = 0; i < a.size(); i++) {
          access.mapRows(i, false, 0);
        }
        StructWriter writer = new StructWriter(out.layout(), governor);
        owned.add(writer);
        writer.bind(out);
        NestedDefinitions.structPack(access, writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case PROPERTIES_PACK -> {
        ArgumentAccess access = new ArgumentAccess(a.toArray(new ValueAccess[0]));
        for (int i = 0; i < a.size(); i++) {
          access.mapRows(i, false, 0);
        }
        StructWriter writer = new StructWriter(out.layout(), governor);
        owned.add(writer);
        writer.bind(out);
        NestedDefinitions.propertiesPack(access, writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case STRUCT_EXTRACT, UNION_EXTRACT -> {
        LogicalType parent = function.children().get(0).type();
        byte[] key = ((RowReferenceEvaluator.Str) arguments.get(1)).bytes();
        int field = NestedFields.fieldIndex(parent, new String(key, StandardCharsets.UTF_8));
        a.get(0).selectChild(NestedFields.childIndex(parent, field));
        ValueWriter writer = new ValueWriter(out.layout(), 1, governor);
        owned.add(writer);
        writer.bind(out);
        MemorySegment bytes = MemorySegment.ofArray(key);
        boolean valid =
            implementation == ScalarImplementation.STRUCT_EXTRACT
                ? NestedDefinitions.structExtract(a.get(0), 0, bytes, 0, key.length, writer, 0)
                : NestedDefinitions.unionExtract(a.get(0), 0, bytes, 0, key.length, writer, 0);
        if (!valid) {
          writer.setNull(0);
        }
        writer.finish();
        return OUTPUT;
      }
      case UNION_VALUE -> {
        UnionWriter writer = new UnionWriter(out.layout(), governor);
        owned.add(writer);
        writer.bind(out);
        NestedDefinitions.unionValue(a.get(0), 0, writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case UNION_TAG -> {
        ValueWriter writer = new ValueWriter(out.layout(), 1, governor);
        owned.add(writer);
        writer.bind(out);
        NestedDefinitions.unionTag(a.get(0), 0, writer, 0);
        writer.finish();
        return OUTPUT;
      }
      case MAP_CREATION -> {
        ListWriter writer = writer(out, governor, owned);
        NestedDefinitions.mapCreate(a.get(0), 0, a.get(1), 0, writer, 0, errors);
        if (errors.takeFailure()) {
          return NestedDefinitions.mapCreateFailure(a.get(0), 0, a.get(1), 0, writer, 0);
        }
        writer.finish();
        return OUTPUT;
      }
      case MAP_KEYS, MAP_VALUES -> {
        ListWriter writer = writer(out, governor, owned);
        if (implementation == ScalarImplementation.MAP_KEYS) {
          NestedDefinitions.mapKeys(a.get(0), 0, writer, 0);
        } else {
          NestedDefinitions.mapValues(a.get(0), 0, writer, 0);
        }
        writer.finish();
        return OUTPUT;
      }
      case MAP_EXTRACT -> {
        Object key = arguments.get(1);
        if (key instanceof RowReferenceEvaluator.Interval interval) {
          return IntervalReference.mapExtract((List<?>) arguments.get(0), interval);
        }
        ListWriter writer = writer(out, governor, owned);
        switch (key) {
          case Boolean b -> NestedDefinitions.mapExtractBool(a.get(0), 0, b, writer, 0);
          case Long l -> NestedDefinitions.mapExtractInt64(a.get(0), 0, l, writer, 0);
          case RowReferenceEvaluator.Date d ->
              NestedDefinitions.mapExtractInt32(a.get(0), 0, d.days(), writer, 0);
          case RowReferenceEvaluator.Str str -> {
            byte[] bytes = str.bytes();
            NestedDefinitions.mapExtractString(
                a.get(0), 0, MemorySegment.ofArray(bytes), 0, bytes.length, writer, 0);
          }
          case InternalId id ->
              NestedDefinitions.mapExtractInternalId(
                  a.get(0), 0, id.tableId(), id.offset(), writer, 0);
          default -> {
            NestedComparator comparator =
                new NestedComparator(KeyShape.of(function.children().get(1).type()), governor);
            owned.add(comparator);
            NestedDefinitions.mapExtractNested(a.get(0), 0, a.get(1), 0, comparator, writer, 0);
          }
        }
        writer.finish();
        return OUTPUT;
      }
      case PATH_NODES, PATH_RELS -> {
        // A path is the struct of its _NODES then _RELS lists.
        a.get(0).selectChild(implementation == ScalarImplementation.PATH_NODES ? 0 : 1);
        ValueWriter writer = new ValueWriter(out.layout(), 1, governor);
        owned.add(writer);
        writer.bind(out);
        boolean valid =
            implementation == ScalarImplementation.PATH_NODES
                ? NestedDefinitions.pathNodes(a.get(0), 0, writer, 0)
                : NestedDefinitions.pathRels(a.get(0), 0, writer, 0);
        if (!valid) {
          writer.setNull(0);
        }
        writer.finish();
        return OUTPUT;
      }
      case IS_TRAIL -> {
        return NestedDefinitions.isTrail(a.get(0), 0);
      }
      case IS_ACYCLIC -> {
        return NestedDefinitions.isAcyclic(a.get(0), 0);
      }
      case PROPERTIES -> {
        LogicalType element = CastRules.elementType(function.children().get(0).type());
        byte[] key = ((RowReferenceEvaluator.Str) arguments.get(1)).bytes();
        a.get(0)
            .selectElementChild(
                NestedFields.fieldIndex(element, new String(key, StandardCharsets.UTF_8)));
        ListWriter writer = writer(out, governor, owned);
        if (!NestedDefinitions.properties(
            a.get(0), 0, MemorySegment.ofArray(key), 0, key.length, writer, 0)) {
          writer.setNull(0);
        }
        writer.finish();
        return OUTPUT;
      }
      case STARTS_WITH, ENDS_WITH -> {
        byte[] text = bytes(arguments, 0);
        byte[] affix = bytes(arguments, 1);
        MemorySegment t = MemorySegment.ofArray(text);
        MemorySegment f = MemorySegment.ofArray(affix);
        return implementation == ScalarImplementation.STARTS_WITH
            ? StringDefinitions.startsWith(t, 0, text.length, f, 0, affix.length)
            : StringDefinitions.endsWith(t, 0, text.length, f, 0, affix.length);
      }
      case STRING_SIZE -> {
        byte[] text = bytes(arguments, 0);
        return StringDefinitions.size(MemorySegment.ofArray(text), 0, text.length);
      }
      case LOWER,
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
          SPLIT_PART -> {
        ValueWriter writer = new ValueWriter(out.layout(), 1, governor);
        owned.add(writer);
        writer.bind(out);
        RuntimeException failure = text(implementation, arguments, writer, errors);
        if (failure != null) {
          return failure;
        }
        writer.finish();
        return OUTPUT;
      }
      default -> throw new AssertionError("no list reference for " + implementation);
    }
  }

  private static byte[] bytes(List<Object> arguments, int index) {
    return ((RowReferenceEvaluator.Str) arguments.get(index)).bytes();
  }

  /** A string function written at row 0; its native error when it fails. */
  private static RuntimeException text(
      ScalarImplementation implementation,
      List<Object> arguments,
      ValueWriter writer,
      ErrorSink errors) {
    byte[] text = bytes(arguments, 0);
    MemorySegment t = MemorySegment.ofArray(text);
    int n = text.length;
    switch (implementation) {
      case LOWER -> {
        StringDefinitions.lower(t, 0, n, writer, 0, errors);
        return errors.takeFailure() ? StringDefinitions.lowerFailure(t, 0, n, writer, 0) : null;
      }
      case UPPER -> {
        StringDefinitions.upper(t, 0, n, writer, 0, errors);
        return errors.takeFailure() ? StringDefinitions.upperFailure(t, 0, n, writer, 0) : null;
      }
      case INITCAP -> {
        StringDefinitions.initCap(t, 0, n, writer, 0, errors);
        return errors.takeFailure() ? StringDefinitions.initCapFailure(t, 0, n, writer, 0) : null;
      }
      case TRIM -> StringDefinitions.trim(t, 0, n, writer, 0);
      case LTRIM -> StringDefinitions.ltrim(t, 0, n, writer, 0);
      case RTRIM -> StringDefinitions.rtrim(t, 0, n, writer, 0);
      case REPEAT -> {
        long count = (Long) arguments.get(1);
        StringDefinitions.repeat(t, 0, n, count, writer, 0, errors);
        return errors.takeFailure()
            ? StringDefinitions.repeatFailure(t, 0, n, count, writer, 0)
            : null;
      }
      case REPLACE -> {
        byte[] search = bytes(arguments, 1);
        byte[] replacement = bytes(arguments, 2);
        StringDefinitions.replace(
            t,
            0,
            n,
            MemorySegment.ofArray(search),
            0,
            search.length,
            MemorySegment.ofArray(replacement),
            0,
            replacement.length,
            writer,
            0);
      }
      case LPAD, RPAD -> {
        long width = (Long) arguments.get(1);
        byte[] pad = bytes(arguments, 2);
        MemorySegment p = MemorySegment.ofArray(pad);
        boolean left = implementation == ScalarImplementation.LPAD;
        if (left) {
          StringDefinitions.lpad(t, 0, n, width, p, 0, pad.length, writer, 0, errors);
        } else {
          StringDefinitions.rpad(t, 0, n, width, p, 0, pad.length, writer, 0, errors);
        }
        if (errors.takeFailure()) {
          return left
              ? StringDefinitions.lpadFailure(t, 0, n, width, p, 0, pad.length, writer, 0)
              : StringDefinitions.rpadFailure(t, 0, n, width, p, 0, pad.length, writer, 0);
        }
      }
      case SUBSTRING ->
          StringDefinitions.substring(
              t, 0, n, (Long) arguments.get(1), (Long) arguments.get(2), writer, 0);
      case LEFT -> StringDefinitions.left(t, 0, n, (Long) arguments.get(1), writer, 0);
      case RIGHT -> StringDefinitions.right(t, 0, n, (Long) arguments.get(1), writer, 0);
      case REVERSE -> StringDefinitions.reverse(t, 0, n, writer, 0);
      case STRING_EXTRACT -> StringDefinitions.extract(t, 0, n, (Long) arguments.get(1), writer, 0);
      case STRING_LIST_EXTRACT ->
          StringDefinitions.listExtract(t, 0, n, (Long) arguments.get(1), writer, 0);
      case SPLIT_PART -> {
        byte[] separator = bytes(arguments, 1);
        StringDefinitions.splitPart(
            t,
            0,
            n,
            MemorySegment.ofArray(separator),
            0,
            separator.length,
            (Long) arguments.get(2),
            writer,
            0);
      }
      default -> throw new AssertionError(implementation);
    }
    return null;
  }

  private static ListWriter writer(
      ValueVector out, MemoryGovernor governor, List<AutoCloseable> owned) {
    ListWriter writer = new ListWriter(out.layout(), governor);
    owned.add(writer);
    writer.bind(out);
    return writer;
  }

  /** A reference value in the vector-builder form: strings as text, dates as day counts. */
  private static Object toVector(Object value) {
    return switch (value) {
      case null -> null;
      case RowReferenceEvaluator.Str s -> new String(s.bytes(), StandardCharsets.UTF_8);
      case RowReferenceEvaluator.Date d -> d.days();
      case RowReferenceEvaluator.Interval i ->
          new Int128((i.months() & 0xFFFFFFFFL) | ((long) i.days() << 32), i.micros());
      case List<?> list -> {
        List<Object> out = new ArrayList<>(list.size());
        for (Object element : list) {
          out.add(toVector(element));
        }
        yield out;
      }
      case NestedTestValues.Struct struct -> {
        List<Object> fields = new ArrayList<>(struct.fields().size());
        for (Object field : struct.fields()) {
          fields.add(toVector(field));
        }
        yield new NestedTestValues.Struct(fields);
      }
      case NestedTestValues.Union union ->
          new NestedTestValues.Union(union.tag(), toVector(union.value()));
      default -> value;
    };
  }

  /** A read-back vector value in reference form, guided by its complete type. */
  private static Object fromVector(Object value, LogicalType type) {
    if (value == null) {
      return null;
    }
    return switch (type.id()) {
      case STRING -> RowReferenceEvaluator.of(value);
      case DATE -> new RowReferenceEvaluator.Date((Integer) value);
      case INTERVAL -> {
        Int128 words = (Int128) value;
        yield new RowReferenceEvaluator.Interval(
            (int) words.low(), (int) (words.low() >> 32), words.high());
      }
      case LIST, ARRAY, MAP -> {
        LogicalType child = CastRules.elementType(type);
        List<Object> out = new ArrayList<>();
        for (Object element : (List<?>) value) {
          out.add(fromVector(element, child));
        }
        yield out;
      }
      case STRUCT -> {
        List<LogicalType.StructField> fields = CastRules.fields(type);
        List<Object> out = new ArrayList<>();
        List<Object> values = ((NestedTestValues.Struct) value).fields();
        for (int i = 0; i < values.size(); i++) {
          out.add(fromVector(values.get(i), fields.get(i).type()));
        }
        yield new NestedTestValues.Struct(out);
      }
      case UNION -> {
        NestedTestValues.Union union = (NestedTestValues.Union) value;
        // A union's member i is native field i + 1, after the tag.
        LogicalType member = CastRules.fields(type).get(union.tag() + 1).type();
        yield new NestedTestValues.Union(union.tag(), fromVector(union.value(), member));
      }
      default -> value;
    };
  }
}
