package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Warmed list kernels allocate a schema-sized constant of shell objects per batch, independent of
 * the parent count and of the element count: constructors, extraction, comparison, membership,
 * slices, movement, ranges, ordering, deduplication, extremes, sums, and the lambdas and the
 * reduce, over a few short lists and many long ones. Capacity reached while warming is reused, so
 * no batch reserves governed memory.
 *
 * <p>The documented allowance: the operand and output view shells of one batch, about one view per
 * schema node per operand, plus, for a lambda, the same per child batch of 2048 elements.
 */
class ListAllocationBudgetTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);

  /** A schema-sized shell allowance per batch, in bytes. */
  private static final long BATCH_SHELL_BYTES = 2048;

  private static ExpressionDescription.Reference list() {
    return new ExpressionDescription.Reference(INT64_LIST, new DataPos(0, 0), source("l"));
  }

  private static ExpressionDescription.Reference int64() {
    return new ExpressionDescription.Reference(LogicalType.INT64, new DataPos(0, 1), source("i"));
  }

  private static ExpressionDescription.Literal literal(long value) {
    return new ExpressionDescription.Literal(LogicalTypeId.INT64, value, source(value + ""));
  }

  /** A list function call over complete types, its kernel chosen like the mapper chooses it. */
  private static ExpressionDescription.Function call(
      String name, LogicalType result, ExpressionDescription... children) {
    List<LogicalTypeId> ids = new ArrayList<>();
    List<PhysicalTypeId> physical = new ArrayList<>();
    for (ExpressionDescription child : children) {
      ids.add(child.type());
      physical.add(child.type().physicalType());
    }
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(ids);
    ScalarImplementation implementation = overload.scalarImplementation();
    KernelDescriptor kernel =
        implementation.choosesKernelByResult()
            ? KernelDescriptors.forTypes(implementation, List.of(INT64_LIST), result).orElseThrow()
            : KernelDescriptors.lookup(
                    implementation,
                    implementation.isVarLength() ? List.of(PhysicalTypeId.ANY) : physical)
                .orElseThrow();
    return new ExpressionDescription.Function(
        overload, kernel, List.of(children), result, source(name));
  }

  private static ExpressionDescription filter() {
    FunctionOverload overload =
        REGISTRY
            .lookup("LIST_FILTER")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.LIST, LogicalTypeId.ANY));
    KernelDescriptor kernel =
        KernelDescriptors.lookup(
                ScalarImplementation.LIST_FILTER, List.of(PhysicalTypeId.LIST, PhysicalTypeId.ANY))
            .orElseThrow();
    ExpressionDescription body =
        call(
            "GREATER_THAN",
            LogicalType.BOOL,
            new ExpressionDescription.LambdaVariable(LogicalType.INT64, "_x", source("x")),
            int64());
    return new ExpressionDescription.ListLambda(
        overload, kernel, list(), List.of("_x"), body, INT64_LIST, source("filter"));
  }

  /** {@code list_reduce(l, (a, b) -> a + b)}, its elements dropping the nulls first. */
  private static ExpressionDescription reduce() {
    FunctionOverload overload =
        REGISTRY
            .lookup("LIST_REDUCE")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.LIST, LogicalTypeId.ANY));
    KernelDescriptor kernel =
        KernelDescriptors.lookup(
                ScalarImplementation.LIST_REDUCE, List.of(PhysicalTypeId.LIST, PhysicalTypeId.ANY))
            .orElseThrow();
    ExpressionDescription body =
        call(
            "+",
            LogicalType.INT64,
            new ExpressionDescription.LambdaVariable(LogicalType.INT64, "_a", source("a")),
            new ExpressionDescription.LambdaVariable(LogicalType.INT64, "_b", source("b")));
    return new ExpressionDescription.ListLambda(
        overload,
        kernel,
        call("LIST_DISTINCT", INT64_LIST, list()),
        List.of("_a", "_b"),
        body,
        LogicalType.INT64,
        source("reduce"));
  }

  private record Case(String name, ExpressionDescription description) {}

  private static List<Case> cases() {
    return List.of(
        new Case("LIST_CREATION", call("LIST_CREATION", INT64_LIST, int64(), literal(1))),
        new Case(
            "ARRAY_VALUE",
            call("ARRAY_VALUE", LogicalType.array(LogicalType.INT64, 2), int64(), int64())),
        new Case("LIST_EXTRACT", call("LIST_EXTRACT", LogicalType.INT64, list(), literal(1))),
        new Case("SIZE", call("SIZE", LogicalType.INT64, list())),
        new Case("EQUALS", call("EQUALS", LogicalType.BOOL, list(), list())),
        new Case("LIST_CONTAINS", call("LIST_CONTAINS", LogicalType.BOOL, list(), int64())),
        new Case("LIST_SLICE", call("LIST_SLICE", INT64_LIST, list(), literal(2), literal(-1))),
        new Case("LIST_CONCAT", call("LIST_CONCAT", INT64_LIST, list(), list())),
        new Case("LIST_REVERSE", call("LIST_REVERSE", INT64_LIST, list())),
        new Case("RANGE", call("RANGE", INT64_LIST, literal(1), literal(40))),
        new Case("LIST_FILTER", filter()),
        new Case("LIST_SORT", call("LIST_SORT", INT64_LIST, list())),
        new Case("LIST_REVERSE_SORT", call("LIST_REVERSE_SORT", INT64_LIST, list())),
        new Case("LIST_DISTINCT", call("LIST_DISTINCT", INT64_LIST, list())),
        new Case("LIST_UNIQUE", call("LIST_UNIQUE", LogicalType.INT64, list())),
        new Case("LIST_HAS_ALL", call("LIST_HAS_ALL", LogicalType.BOOL, list(), list())),
        new Case("LIST_MIN", call("LIST_MIN", LogicalType.INT64, list())),
        new Case("LIST_MAX", call("LIST_MAX", LogicalType.INT64, list())),
        new Case("LIST_ANY_VALUE", call("LIST_ANY_VALUE", LogicalType.INT64, list())),
        new Case("LIST_SUM", call("LIST_SUM", LogicalType.INT64, list())),
        new Case("LIST_REDUCE", reduce()));
  }

  /** One chunk of a list column and an INT64 column, {@code rows} parents of {@code length}. */
  private static Batch workload(int rows, int length) {
    Batch batch = new Batch();
    int chunk = batch.addChunk(rows);
    List<Object> lists = new ArrayList<>(rows);
    List<Object> ints = new ArrayList<>(rows);
    for (int r = 0; r < rows; r++) {
      if (r % 13 == 5) {
        lists.add(null);
      } else {
        List<Object> list = new ArrayList<>(length);
        for (int e = 0; e < length; e++) {
          list.add(e % 7 == 3 ? null : (long) (r + e));
        }
        lists.add(list);
      }
      ints.add(r % 11 == 0 ? null : (long) r);
    }
    batch.add(
        chunk,
        NestedTestValues.vector(
            INT64_LIST, lists, batch.chunk(chunk).state(), batch.governor, batch.scope));
    batch.add(
        chunk,
        NestedTestValues.vector(
            LogicalType.INT64, ints, batch.chunk(chunk).state(), batch.governor, batch.scope));
    batch.select(chunk, SelectionForm.ALL, null, rows);
    return batch;
  }

  @Tag("allocation")
  @Test
  @Timeout(600)
  void warmedListBatchesAllocateOnlyTheirShells() {
    // Few short lists, many short lists, few long lists: parent and element counts vary apart.
    int[][] shapes = {{64, 3}, {2048, 3}, {64, 1000}};
    for (Case c : cases()) {
      long[] bytes = new long[shapes.length];
      for (int s = 0; s < shapes.length; s++) {
        try (Batch batch = workload(shapes[s][0], shapes[s][1])) {
          ExpressionEvaluator evaluator = batch.evaluator(c.description());
          Runnable run = evaluator::evaluate;
          for (int i = 0; i < 2_000; i++) {
            run.run();
          }
          long owners = batch.ownersAllocated();
          bytes[s] = AllocationBudget.bytesPerIteration(200, 500, run);
          assertEquals(owners, batch.ownersAllocated(), c.name() + ": governed allocation");
        }
      }
      for (int s = 0; s < shapes.length; s++) {
        // The lambda's shells repeat per child batch of 2048 elements.
        long childBatches =
            switch (c.name()) {
              case "LIST_FILTER" ->
                  Math.max(
                      1, (long) shapes[s][0] * shapes[s][1] / ListLambdaEvaluator.CHILD_BATCH + 1);
              default -> 1;
            };
        long budget = BATCH_SHELL_BYTES * childBatches;
        if (bytes[s] > budget) {
          throw new AssertionError(
              c.name()
                  + " allocated "
                  + bytes[s]
                  + " bytes per batch of "
                  + shapes[s][0]
                  + " lists of "
                  + shapes[s][1]
                  + "; budget "
                  + budget);
        }
      }
    }
  }
}
