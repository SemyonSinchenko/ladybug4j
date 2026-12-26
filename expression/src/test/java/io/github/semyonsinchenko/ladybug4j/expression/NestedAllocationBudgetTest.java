package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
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
 * Warmed struct, map and union kernels allocate a schema-sized constant of shell objects per batch,
 * independent of the row count and of the map entry count: {@code STRUCT_PACK}, {@code
 * STRUCT_EXTRACT}, {@code MAP}, {@code MAP_EXTRACT}, {@code UNION_VALUE}, and struct comparison.
 * Capacity reached while warming is reused, so no batch reserves governed memory; a failing {@code
 * MAP} publishes nothing and leaves no outstanding bytes once the batch closes.
 *
 * <p>The documented allowance: the operand and output view shells of one batch, about one view per
 * schema node per operand.
 */
@Timeout(600)
class NestedAllocationBudgetTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final LogicalType STRUCT =
      LogicalType.struct(
          List.of(
              new StructField("a", LogicalType.INT64), new StructField("b", LogicalType.STRING)));
  private static final LogicalType MAP = LogicalType.map(LogicalType.STRING, LogicalType.INT64);
  private static final LogicalType KEYS = LogicalType.list(LogicalType.STRING);
  private static final LogicalType VALUES = LogicalType.list(LogicalType.INT64);

  /** A schema-sized shell allowance per batch, in bytes. */
  private static final long BATCH_SHELL_BYTES = 2048;

  private static ExpressionDescription.Reference ref(LogicalType type, int slot, String name) {
    return new ExpressionDescription.Reference(type, new DataPos(0, slot), source(name));
  }

  /** A struct, map or union call over complete types, its kernel chosen as the mapper chooses. */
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
        KernelDescriptors.lookup(
                implementation,
                implementation.isVarLength() ? List.of(PhysicalTypeId.ANY) : physical)
            .orElseThrow();
    return new ExpressionDescription.Function(
        overload, kernel, List.of(children), result, source(name));
  }

  private record Case(String name, ExpressionDescription description) {}

  private static List<Case> cases() {
    ExpressionDescription struct = ref(STRUCT, 0, "st");
    ExpressionDescription map = ref(MAP, 1, "mp");
    ExpressionDescription keys = ref(KEYS, 2, "k");
    ExpressionDescription values = ref(VALUES, 3, "v");
    ExpressionDescription int64 = ref(LogicalType.INT64, 4, "i");
    ExpressionDescription string = ref(LogicalType.STRING, 5, "s");
    return List.of(
        new Case("STRUCT_PACK", call("STRUCT_PACK", STRUCT, int64, string)),
        new Case(
            "STRUCT_EXTRACT",
            call("STRUCT_EXTRACT", LogicalType.STRING, struct, Descriptions.string("b"))),
        new Case("MAP", call("MAP", MAP, keys, values)),
        new Case("MAP_EXTRACT", call("MAP_EXTRACT", VALUES, map, string)),
        new Case(
            "UNION_VALUE",
            call(
                "UNION_VALUE",
                LogicalType.union(List.of(new StructField("v", LogicalType.INT64))),
                int64)),
        new Case("EQUALS", call("EQUALS", LogicalType.BOOL, struct, struct)),
        new Case("LESS_THAN", call("LESS_THAN", LogicalType.BOOL, struct, struct)));
  }

  /**
   * One chunk of a struct, a map, key and value lists, an INT64 and a STRING column, {@code rows}
   * rows whose maps and lists hold {@code entries} entries.
   */
  private static Batch workload(int rows, int entries) {
    Batch batch = new Batch();
    int chunk = batch.addChunk(rows);
    List<Object> structs = new ArrayList<>(rows);
    List<Object> maps = new ArrayList<>(rows);
    List<Object> keys = new ArrayList<>(rows);
    List<Object> values = new ArrayList<>(rows);
    List<Object> ints = new ArrayList<>(rows);
    List<Object> strings = new ArrayList<>(rows);
    for (int r = 0; r < rows; r++) {
      structs.add(r % 13 == 5 ? null : NestedTestValues.struct((long) r, r % 7 == 2 ? null : "s"));
      List<Object> map = new ArrayList<>(entries);
      List<Object> key = new ArrayList<>(entries);
      List<Object> value = new ArrayList<>(entries);
      for (int e = 0; e < entries; e++) {
        String text = String.valueOf((char) ('a' + (r + e) % 5));
        map.add(NestedTestValues.struct(text, (long) e));
        key.add(text);
        value.add(e % 7 == 3 ? null : (long) e);
      }
      maps.add(r % 11 == 4 ? null : map);
      keys.add(key);
      values.add(value);
      ints.add(r % 11 == 0 ? null : (long) r);
      strings.add(String.valueOf((char) ('a' + r % 5)));
    }
    add(batch, chunk, STRUCT, structs);
    add(batch, chunk, MAP, maps);
    add(batch, chunk, KEYS, keys);
    add(batch, chunk, VALUES, values);
    add(batch, chunk, LogicalType.INT64, ints);
    add(batch, chunk, LogicalType.STRING, strings);
    batch.select(chunk, SelectionForm.ALL, null, rows);
    return batch;
  }

  private static void add(Batch batch, int chunk, LogicalType type, List<Object> values) {
    batch.add(
        chunk,
        NestedTestValues.vector(
            type, values, batch.chunk(chunk).state(), batch.governor, batch.scope));
  }

  @Tag("allocation")
  @Test
  void warmedNestedBatchesAllocateOnlyTheirShells() {
    // Few rows of short maps, many rows of short maps, few rows of long maps.
    int[][] shapes = {{64, 3}, {2048, 3}, {64, 400}};
    for (Case c : cases()) {
      for (int[] shape : shapes) {
        try (Batch batch = workload(shape[0], shape[1])) {
          ExpressionEvaluator evaluator = batch.evaluator(c.description());
          Runnable run = evaluator::evaluate;
          for (int i = 0; i < 2_000; i++) {
            run.run();
          }
          long owners = batch.ownersAllocated();
          long arenas = batch.arenasCreated();
          long registrations = batch.scopeRegistrations();
          long bytes = AllocationBudget.bytesPerIteration(200, 500, run);
          assertEquals(owners, batch.ownersAllocated(), c.name() + ": governed allocation");
          assertEquals(arenas, batch.arenasCreated(), c.name() + ": arena creation");
          assertEquals(
              registrations, batch.scopeRegistrations(), c.name() + ": scope registration");
          assertTrue(
              bytes <= BATCH_SHELL_BYTES,
              c.name()
                  + " allocated "
                  + bytes
                  + " bytes per batch of "
                  + shape[0]
                  + " rows of "
                  + shape[1]
                  + " entries");
        }
      }
    }
  }

  @Test
  void aFailingMapPublishesNothingAndLeavesNothingBehind() {
    List<Object> keys = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    for (int row = 0; row < 16; row++) {
      keys.add(NestedTestValues.list("a", "b"));
      // Row 9's value list is one short: the whole batch fails at that row.
      values.add(row == 9 ? NestedTestValues.list(1L) : NestedTestValues.list(1L, 2L));
    }
    Batch batch = new Batch();
    int chunk = batch.addChunk(keys.size());
    add(batch, chunk, KEYS, keys);
    add(batch, chunk, VALUES, values);
    batch.select(chunk, SelectionForm.ALL, null, keys.size());
    ExpressionEvaluator evaluator =
        batch.evaluator(call("MAP", MAP, ref(KEYS, 0, "k"), ref(VALUES, 1, "v")));
    ExpressionEvaluationException failure =
        org.junit.jupiter.api.Assertions.assertThrows(
            ExpressionEvaluationException.class, evaluator::evaluate);
    assertEquals("Runtime exception: Unaligned key list and value list.", failure.nativeMessage());
    assertEquals(9, failure.row());
    assertEquals(0, evaluator.resultVector().count(), "no partial publication");
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }

  @Test
  void deniedMapGrowthFailsManagedAndLeavesNothingBehind() {
    List<Object> keys = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    for (int row = 0; row < 16; row++) {
      List<Object> key = new ArrayList<>();
      List<Object> value = new ArrayList<>();
      for (int e = 0; e < (row == 7 ? 60_000 : 2); e++) {
        key.add("k");
        value.add((long) e);
      }
      keys.add(key);
      values.add(value);
    }
    Batch batch = new Batch(1L << 22);
    int chunk = batch.addChunk(keys.size());
    add(batch, chunk, KEYS, keys);
    add(batch, chunk, VALUES, values);
    batch.select(chunk, SelectionForm.ALL, null, keys.size());
    ExpressionEvaluator evaluator =
        batch.evaluator(call("MAP", MAP, ref(KEYS, 0, "k"), ref(VALUES, 1, "v")));
    RuntimeException failure =
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, evaluator::evaluate);
    boolean denied = false;
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      denied |= cause instanceof MemoryLimitExceededException;
    }
    assertTrue(denied, failure.toString());
    assertEquals(0, evaluator.resultVector().count(), "no partial publication");
    batch.close();
    assertEquals(0, batch.governor.outstandingBytes());
  }
}
