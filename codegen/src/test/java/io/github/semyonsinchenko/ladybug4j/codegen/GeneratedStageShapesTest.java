package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Generated stages of the CASE, two-word, string, internal-ID, word-filter, fallible-projection and
 * mixed flat-and-unflat shapes against the scalar evaluators, with dense loops and with the set-bit
 * loop only: outputs, validity, selection, the per-operator counters and the first error (row and
 * message) are equal. Half the batches keep extreme values, so the fallible nodes fail. Also: a
 * literal never enters the class bytes, and an unresolvable definition fails the region with {@code
 * EMIT_FAILED}.
 */
class GeneratedStageShapesTest {

  /** One region and the inputs the stage and the scalar evaluators run. */
  private record Case(
      String name,
      ExpressionStageRegion region,
      List<RegionHarness.ChunkSpec> chunks,
      List<RegionHarness.Batch> batches,
      List<DataPos> watched,
      ExecutionParameters parameters) {

    Case(
        String name,
        ExpressionStageRegion region,
        List<RegionHarness.ChunkSpec> chunks,
        List<RegionHarness.Batch> batches,
        List<DataPos> watched) {
      this(name, region, chunks, batches, watched, ExecutionParameters.of(new Object[0]));
    }
  }

  /**
   * Chunk 0: x, y and k INT64, s STRING, big INT128, iv INTERVAL, d DOUBLE, i INT32, b BOOL, id
   * INTERNAL_ID, then the outputs. Chunk 1 is flat: fx INT64, fs STRING, fbig INT128, fiv INTERVAL,
   * then its outputs. The last output of each chunk is a STRING.
   */
  private static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false,
              List.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.INT64,
                  LogicalTypeId.INT64,
                  LogicalTypeId.STRING,
                  LogicalTypeId.INT128,
                  LogicalTypeId.INTERVAL,
                  LogicalTypeId.DOUBLE,
                  LogicalTypeId.INT32,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.INT64,
                  LogicalTypeId.INT64,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INT128,
                  LogicalTypeId.INT128,
                  LogicalTypeId.INTERVAL,
                  LogicalTypeId.DOUBLE,
                  LogicalTypeId.STRING),
              List.of(10, 11, 12, 13, 14, 15, 16, 17),
              false),
          new RegionHarness.ChunkSpec(
              true,
              List.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.STRING,
                  LogicalTypeId.INT128,
                  LogicalTypeId.INTERVAL,
                  LogicalTypeId.INT64,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.STRING),
              List.of(4, 5, 6),
              false));

  private static final int OUT_LONG = 10;
  private static final int OUT_LONG2 = 11;
  private static final int OUT_BOOL = 12;
  private static final int OUT_BIG = 13;
  private static final int OUT_BIG2 = 14;
  private static final int OUT_INTERVAL = 15;
  private static final int OUT_DOUBLE = 16;
  private static final int OUT_STRING = 17;

  private static ExpressionDescription x() {
    return ref(LogicalTypeId.INT64, 0, 0);
  }

  private static ExpressionDescription y() {
    return ref(LogicalTypeId.INT64, 0, 1);
  }

  private static ExpressionDescription k() {
    return ref(LogicalTypeId.INT64, 0, 2);
  }

  private static ExpressionDescription s() {
    return ref(LogicalTypeId.STRING, 0, 3);
  }

  private static ExpressionDescription big() {
    return ref(LogicalTypeId.INT128, 0, 4);
  }

  private static ExpressionDescription iv() {
    return ref(LogicalTypeId.INTERVAL, 0, 5);
  }

  private static ExpressionDescription d() {
    return ref(LogicalTypeId.DOUBLE, 0, 6);
  }

  private static ExpressionDescription i() {
    return ref(LogicalTypeId.INT32, 0, 7);
  }

  private static ExpressionDescription b() {
    return ref(LogicalTypeId.BOOL, 0, 8);
  }

  private static ExpressionDescription id() {
    return ref(LogicalTypeId.INTERNAL_ID, 0, 9);
  }

  private static ExpressionDescription fx() {
    return ref(LogicalTypeId.INT64, 1, 0);
  }

  private static ExpressionDescription fs() {
    return ref(LogicalTypeId.STRING, 1, 1);
  }

  private static ExpressionDescription fbig() {
    return ref(LogicalTypeId.INT128, 1, 2);
  }

  private static ExpressionDescription fiv() {
    return ref(LogicalTypeId.INTERVAL, 1, 3);
  }

  private static ExpressionDescription int64(long value) {
    return literal(LogicalTypeId.INT64, value);
  }

  private static ExpressionDescription int128(long low, long high) {
    return new ExpressionDescription.Literal(
        LogicalType.of(LogicalTypeId.INT128), new Int128(low, high), TestRegions.source("i128"));
  }

  private static ExpressionDescription.Case caseOf(
      LogicalTypeId type,
      List<ExpressionDescription> whens,
      List<ExpressionDescription> thens,
      ExpressionDescription otherwise) {
    return new ExpressionDescription.Case(
        whens, thens, otherwise, LogicalType.of(type), TestRegions.source("case"));
  }

  private static ExpressionStageRegion.Computed out(ExpressionDescription value, int slot) {
    return computed(value, 0, slot, false);
  }

  /**
   * Seeded batches over every selection form, tails, word edges and sliced bases: half keep the
   * generator's extremes, which make the fallible nodes fail; half hold small integers and
   * intervals, so the regions run to the end.
   */
  private static List<RegionHarness.Batch> mixedBatches(long seed) {
    Random random = new Random(seed);
    int[] rows = {2048, 1, 63, 64, 65, 300, 1000, 2047};
    List<RegionHarness.Batch> batches = new ArrayList<>();
    for (int n = 0; n < 16; n++) {
      int count = rows[n % rows.length];
      int base = count + 3 <= RegionHarness.capacity() ? n % 3 : 0;
      SelectionForm form = SelectionForm.values()[n % 3];
      int selected = form == SelectionForm.ALL ? 100 : new int[] {5, 50, 95}[n % 3];
      RegionHarness.Batch batch =
          TestStages.batch(random, CHUNKS, count, base, form, selected, n % 4 == 0 ? 0 : 20);
      batches.add(n % 2 == 0 ? batch : small(batch));
    }
    return batches;
  }

  /** Replaces the integer and interval inputs by small values no kernel fails on, but zero. */
  private static RegionHarness.Batch small(RegionHarness.Batch batch) {
    for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
      Object[][] values = chunk.values();
      boolean flat = values.length == CHUNKS.get(1).types().size();
      int[] longs = flat ? new int[] {0} : new int[] {0, 1, 2};
      int[] bigs = flat ? new int[] {2} : new int[] {4};
      int[] intervals = flat ? new int[] {3} : new int[] {5};
      for (int row = 0; row < chunk.rows(); row++) {
        for (int slot : longs) {
          if (values[slot][row] != null) {
            values[slot][row] = (long) (row % 7) - 3;
          }
        }
        for (int slot : bigs) {
          if (values[slot][row] != null) {
            values[slot][row] = new Int128(row % 11 - 5, row % 11 < 5 ? -1L : 0L);
          }
        }
        for (int slot : intervals) {
          if (values[slot][row] != null) {
            values[slot][row] =
                new Int128(IntervalMath.word0(row % 5 - 2, row % 7 - 3), (row % 3) * 1000L);
          }
        }
      }
    }
    return batch;
  }

  private static Case mixed(String name, long seed, ExpressionStageRegion region) {
    List<DataPos> watched = new ArrayList<>();
    for (ExpressionStageRegion.Step step : region.steps()) {
      if (step instanceof ExpressionStageRegion.ProjectionStep projection) {
        for (ExpressionStageRegion.Computed computed : projection.computed()) {
          watched.add(computed.target());
        }
      }
    }
    return new Case(name, region, CHUNKS, mixedBatches(seed), watched);
  }

  /**
   * The compare-to-bitmask flavor: every signed comparison of an {@code INT64} or {@code INT32}
   * column with a constant, either operand order, equals the scalar evaluators with the flavor and
   * in the forced scalar mode, over every selection form, tails, word edges, sliced bases and
   * nulls; the flavor evaluates whole words of {@code ALL} batches only.
   */
  @Test
  void compareFlavorEqualsScalarAndForcedScalar() {
    String[] ops = {
      "EQUALS", "NOT_EQUALS", "LESS_THAN", "LESS_THAN_EQUALS", "GREATER_THAN", "GREATER_THAN_EQUALS"
    };
    CodegenOptions forced =
        CodegenOptions.defaults().withFault(CodegenOptions.Fault.SCALAR_FLAVORS);
    long flavorRows = 0;
    long forcedFlavorRows = 0;
    int seed = 1510;
    for (String op : ops) {
      List<ExpressionStageRegion> regions =
          List.of(
              region(filter(1, call(op, x(), int64(0)), 0)),
              region(filter(1, call(op, int64(1), x()), 0)),
              region(
                  filter(
                      1,
                      call(op, ref(LogicalTypeId.INT32, 0, 7), literal(LogicalTypeId.INT32, 3)),
                      0)),
              region(
                  filter(
                      1,
                      call(op, literal(LogicalTypeId.INT32, -2), ref(LogicalTypeId.INT32, 0, 7)),
                      0)));
      for (ExpressionStageRegion region : regions) {
        Case c = mixed(op + " flavor", seed++, region);
        check(c);
        RegionCompilation withFlavor = TestStages.compile(c.region());
        RegionCompilation scalarOnly = TestStages.compile(c.region(), forced);
        for (int n = 0; n < c.batches().size(); n++) {
          RegionHarness.Spec spec =
              new RegionHarness.Spec(
                  c.region(), c.chunks(), List.of(c.batches().get(n)), c.watched());
          String label = c.name() + " batch " + n;
          RegionHarness.Run scalar =
              RegionHarness.run(spec, StageBindings.NONE, 1, -1, c.parameters());
          RegionHarness.Run flavored = run(spec, withFlavor, c.parameters());
          RegionHarness.Run plain = run(spec, scalarOnly, c.parameters());
          assertSameRun(spec, scalar, flavored, label);
          assertSameRun(spec, scalar, plain, label + " forced scalar");
          flavorRows += rows(flavored.profile(), QueryProfile.Metric.VECTOR_FLAVOR_ROWS);
          forcedFlavorRows += rows(plain.profile(), QueryProfile.Metric.VECTOR_FLAVOR_ROWS);
        }
      }
    }
    assertTrue(flavorRows > 0, "the flavor evaluated no word");
    assertEquals(0, flavorRows % 64, "the flavor evaluates whole words only");
    assertEquals(0, forcedFlavorRows, "the forced scalar mode never runs the flavor");
  }

  private static long rows(QueryProfile profile, QueryProfile.Metric metric) {
    long total = 0;
    for (int operator = 0; operator < 4; operator++) {
      total += profile.get(metric, operator);
    }
    return total;
  }

  @Test
  void caseRegionsEqualScalar() {
    List<Case> cases =
        List.of(
            mixed(
                "branch-free CASE",
                1,
                region(
                    projection(
                        1,
                        out(
                            caseOf(
                                LogicalTypeId.INT64,
                                List.of(call("GREATER_THAN", x(), int64(0))),
                                List.of(x()),
                                int64(0)),
                            OUT_LONG)))),
            mixed(
                "branch-free CASE of three alternatives over a flat value",
                2,
                region(
                    Set.of(1),
                    projection(
                        1,
                        out(
                            caseOf(
                                LogicalTypeId.INT64,
                                List.of(
                                    call("GREATER_THAN", x(), fx()),
                                    call("LESS_THAN", y(), int64(0)),
                                    b()),
                                List.of(y(), fx(), x()),
                                literal(LogicalTypeId.INT64, null)),
                            OUT_LONG)))),
            mixed(
                "guarded division",
                3,
                region(
                    projection(
                        1,
                        out(
                            caseOf(
                                LogicalTypeId.INT64,
                                List.of(call("EQUALS", x(), int64(0))),
                                List.of(int64(0)),
                                call("/", int64(10), x())),
                            OUT_LONG)))),
            mixed(
                "guarded CASE errors in row order",
                4,
                region(
                    projection(
                        1,
                        out(
                            caseOf(
                                LogicalTypeId.INT64,
                                List.of(call("GREATER_THAN_EQUALS", x(), int64(0))),
                                List.of(call("/", int64(10), x())),
                                call("*", x(), int64(Long.MAX_VALUE))),
                            OUT_LONG)))),
            mixed(
                "nested guarded CASE",
                5,
                region(
                    projection(
                        1,
                        out(
                            caseOf(
                                LogicalTypeId.INT64,
                                List.of(call("NOT_EQUALS", x(), int64(0))),
                                List.of(
                                    caseOf(
                                        LogicalTypeId.INT64,
                                        List.of(call("GREATER_THAN", x(), int64(0))),
                                        List.of(call("/", int64(10), x())),
                                        call("NEGATE", call("/", int64(10), x())))),
                                int64(0)),
                            OUT_LONG)))),
            mixed(
                "Boolean CASE filter",
                6,
                region(
                    filter(
                        1,
                        caseOf(
                            LogicalTypeId.BOOL,
                            List.of(call("GREATER_THAN", x(), int64(0))),
                            List.of(b()),
                            call("NOT", b())),
                        0))),
            mixed(
                "flat CASE read by a rows run",
                7,
                region(
                    Set.of(1),
                    filter(
                        1,
                        call(
                            "LESS_THAN",
                            x(),
                            caseOf(
                                LogicalTypeId.INT64,
                                List.of(call("GREATER_THAN", fx(), int64(0))),
                                List.of(fx()),
                                int64(5))),
                        0))),
            mixed(
                "double CASE projection and a guarded CASE in one run",
                8,
                region(
                    projection(
                        1,
                        out(
                            caseOf(
                                LogicalTypeId.DOUBLE,
                                List.of(call("LESS_THAN", d(), literal(LogicalTypeId.DOUBLE, 0.0))),
                                List.of(call("NEGATE", d())),
                                d()),
                            OUT_DOUBLE),
                        out(
                            caseOf(
                                LogicalTypeId.INT64,
                                List.of(b()),
                                List.of(call("+", x(), y())),
                                call("-", x(), y())),
                            OUT_LONG2)))));
    checkAll(cases);
  }

  @Test
  void twoWordRegionsEqualScalar() {
    List<Case> cases =
        List.of(
            mixed(
                "INT128 filter and arithmetic with overflow",
                11,
                region(
                    filter(1, call("GREATER_THAN", big(), int128(0, 0)), 0),
                    projection(
                        2,
                        out(
                            TestRegions.call(
                                "*", LogicalType.of(LogicalTypeId.INT128), big(), int128(3, 0)),
                            OUT_BIG),
                        out(
                            TestRegions.call(
                                "+",
                                LogicalType.of(LogicalTypeId.INT128),
                                big(),
                                TestRegions.cast(x(), LogicalType.of(LogicalTypeId.INT128))),
                            OUT_BIG2)))),
            mixed(
                "INT128 scratch read by a later filter",
                12,
                region(
                    projection(
                        1,
                        out(
                            TestRegions.call(
                                "-", LogicalType.of(LogicalTypeId.INT128), big(), int128(1, 0)),
                            OUT_BIG)),
                    filter(2, call("LESS_THAN", ref(LogicalTypeId.INT128, 0, OUT_BIG), big()), 0))),
            mixed(
                "flat INT128 call read by a rows run",
                13,
                region(
                    Set.of(1),
                    projection(
                        1,
                        out(
                            TestRegions.call(
                                "+",
                                LogicalType.of(LogicalTypeId.INT128),
                                big(),
                                TestRegions.call(
                                    "*", LogicalType.of(LogicalTypeId.INT128), fbig(), fbig())),
                            OUT_BIG)))),
            mixed(
                "INTERVAL arithmetic with overflow and a zero divisor",
                14,
                region(
                    Set.of(1),
                    filter(1, call("LESS_THAN", iv(), fiv()), 0),
                    projection(
                        2,
                        out(call("+", iv(), call("+", fiv(), fiv())), OUT_INTERVAL),
                        out(
                            caseOf(
                                LogicalTypeId.BOOL,
                                List.of(call("EQUALS", k(), int64(0))),
                                List.of(literal(LogicalTypeId.BOOL, false)),
                                call("EQUALS", call("/", iv(), k()), call("*", iv(), k()))),
                            OUT_BOOL)))));
    checkAll(cases);
  }

  @Test
  void stringIdWordFilterFallibleAndFlatRegionsEqualScalar() {
    Utf8ConstantPool strings = new Utf8ConstantPool();
    List<Case> cases = new ArrayList<>();
    cases.add(
        new Case(
            "mixed region with strings, IDs, two filters and two projections",
            GeneratedRegionStateTest.mixedRegion(),
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(21, 48),
            List.of(new DataPos(0, 6), new DataPos(0, 7))));
    cases.add(
        mixed(
            "strings against flat strings, literals and containment",
            21,
            region(
                Set.of(1),
                filter(1, call("LESS_THAN", s(), fs()), 0),
                projection(
                    2,
                    out(
                        call(
                            "OR",
                            call("CONTAINS", s(), string("é")),
                            call("EQUALS", s(), string(StageBytecodeEmitterTest.HOSTILE))),
                        OUT_BOOL)))));
    cases.add(
        mixed(
            "internal IDs",
            22,
            region(
                filter(1, call("AND", call("EQUALS", id(), id()), call("IS_NOT_NULL", id())), 0))));
    cases.add(
        mixed(
            "word filters",
            23,
            region(filter(1, call("LESS_THAN", d(), literal(LogicalTypeId.DOUBLE, 0.0)), 0))));
    cases.add(
        mixed(
            "word filter over a computed chain",
            24,
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        call("+", call("*", d(), literal(LogicalTypeId.DOUBLE, 2.0)), d()),
                        literal(LogicalTypeId.DOUBLE, -100.0)),
                    0))));
    cases.add(
        mixed(
            "word filter against a null literal",
            25,
            region(filter(1, call("LESS_THAN", y(), literal(LogicalTypeId.INT64, null)), 0))));
    cases.add(
        mixed(
            "two filters in one run",
            26,
            region(
                filter(1, call("GREATER_THAN", i(), literal(LogicalTypeId.INT32, 0)), 0),
                filter(2, call("LESS_THAN", d(), literal(LogicalTypeId.DOUBLE, 1.5)), 0))));
    cases.add(
        mixed(
            "fallible projection",
            27,
            region(projection(1, out(call("+", x(), int64(Long.MAX_VALUE - 10)), OUT_LONG)))));
    cases.add(
        mixed(
            "word filter, fallible projection and scratch read by a later filter",
            28,
            region(
                filter(
                    1,
                    call(
                        "AND",
                        call("LESS_THAN", x(), int64(1000)),
                        call("LESS_THAN", i(), literal(LogicalTypeId.INT32, 900))),
                    0),
                projection(
                    2,
                    out(call("GREATER_THAN", call("+", x(), int64(7)), int64(3)), OUT_BOOL),
                    out(call("/", y(), x()), OUT_LONG)),
                filter(
                    3, call("OR", ref(LogicalTypeId.BOOL, 0, OUT_BOOL), call("IS_NULL", s())), 0),
                filter(4, call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, OUT_LONG), y()), 0))));
    cases.add(
        mixed(
            "flat filter, then rows",
            29,
            region(
                Set.of(1),
                filter(1, call("GREATER_THAN", fx(), int64(-2)), -1),
                projection(2, out(call("+", x(), fx()), OUT_LONG)))));
    cases.add(
        mixed(
            "flat projection to a flat output",
            30,
            region(
                Set.of(1),
                projection(
                    1,
                    computed(call("+", fx(), fx()), 1, 4, true),
                    computed(call("EQUALS", fs(), string("a")), 1, 5, true),
                    out(call("-", x(), fx()), OUT_LONG)))));
    cases.add(
        mixed(
            "fallible flat node in a rows run's prelude",
            31,
            region(
                Set.of(1),
                projection(
                    1, out(call("+", x(), call("*", fx(), int64(Long.MAX_VALUE))), OUT_LONG)))));
    cases.add(
        mixed(
            "fallible flat filter in a batch run",
            32,
            region(
                Set.of(1),
                filter(
                    1, call("GREATER_THAN", call("*", fx(), int64(Long.MAX_VALUE)), int64(0)), -1),
                filter(2, call("GREATER_THAN", x(), fx()), 0))));
    cases.add(
        new Case(
            "string parameter",
            region(
                filter(
                    1,
                    call(
                        "EQUALS",
                        s(),
                        new ExpressionDescription.Parameter(
                            LogicalType.STRING, 0, TestRegions.source("$p"))),
                    0)),
            CHUNKS,
            mixedBatches(33),
            List.of(),
            ExecutionParameters.of(new Object[] {strings.encode("ab")})));
    checkAll(cases);
  }

  /**
   * A projected CASE whose every result is a STRING constant (a literal, a parameter or null) runs
   * generated as a choice of constants and writes the same strings, nulls and selection as the
   * scalar evaluators: guarded and branch-free conditions, a flat target, a null ELSE, and a
   * parameter result with a string and with a null value.
   */
  @Test
  void stringConstantCaseRegionsEqualScalar() {
    Utf8ConstantPool strings = new Utf8ConstantPool();
    ExpressionDescription parameter =
        new ExpressionDescription.Parameter(LogicalType.STRING, 0, TestRegions.source("$p"));
    List<Case> cases = new ArrayList<>();
    cases.add(
        mixed(
            "string literal CASE",
            41,
            region(
                projection(
                    1,
                    out(
                        caseOf(
                            LogicalTypeId.STRING,
                            List.of(
                                call("GREATER_THAN", x(), int64(0)),
                                call("LESS_THAN", y(), int64(0))),
                            List.of(string("positive"), string("")),
                            string("a longer string than twelve bytes")),
                        OUT_STRING)))));
    cases.add(
        mixed(
            "string CASE with a null ELSE after a guarded division",
            42,
            region(
                projection(
                    1,
                    out(
                        new ExpressionDescription.Case(
                            List.of(call("GREATER_THAN", call("/", x(), y()), int64(0)), b()),
                            List.of(string("q"), literal(LogicalTypeId.STRING, null)),
                            literal(LogicalTypeId.STRING, null),
                            LogicalType.STRING,
                            TestRegions.source("case")),
                        OUT_STRING)))));
    cases.add(
        mixed(
            "flat string CASE",
            43,
            region(
                Set.of(1),
                projection(
                    1,
                    computed(
                        caseOf(
                            LogicalTypeId.STRING,
                            List.of(call("GREATER_THAN", fx(), int64(0))),
                            List.of(string("up")),
                            string("down")),
                        1,
                        6,
                        true),
                    out(call("+", x(), fx()), OUT_LONG)))));
    cases.add(
        new Case(
            "string parameter CASE",
            region(
                projection(
                    1,
                    out(
                        caseOf(
                            LogicalTypeId.STRING,
                            List.of(call("EQUALS", s(), string("a"))),
                            List.of(parameter),
                            string("other")),
                        OUT_STRING))),
            CHUNKS,
            mixedBatches(44),
            List.of(new DataPos(0, OUT_STRING)),
            ExecutionParameters.of(new Object[] {strings.encode("from a parameter")})));
    cases.add(
        new Case(
            "null string parameter CASE",
            cases.getLast().region(),
            CHUNKS,
            mixedBatches(45),
            List.of(new DataPos(0, OUT_STRING)),
            ExecutionParameters.of(new Object[] {null})));
    checkAll(cases);
  }

  /**
   * Gate of the split to the method size: a filter and a projection over one sum of 24 fallible
   * terms, whose run method exceeds the split size at 64 nodes per run, compile under the default
   * options from a partition with fewer nodes per run and keep their dense loops; values, validity,
   * selection, counters and the first error equal the scalar evaluators'.
   */
  @Test
  void aRegionSplitToTheMethodSizeEqualsScalar() {
    ExpressionDescription total = null;
    for (int t = 0; t < 24; t++) {
      ExpressionDescription term =
          call("%", call("+", call("*", x(), y()), int64(t)), int64(7 + t));
      total = total == null ? term : call("+", total, term);
    }
    ExpressionStageRegion region =
        region(
            Set.of(1),
            filter(1, call("GREATER_THAN", total, int64(-40)), 0),
            projection(2, out(total, OUT_LONG)));
    RegionCompilation analyzed = RegionCompilation.analyze(null, region);
    int unsplit =
        StageCompiler.largestMethod(
            StageBytecodeEmitter.emit(analyzed.ir, analyzed.partition, "Stage_unsplit", true));
    assertTrue(unsplit > CodegenOptions.SPLIT_METHOD_BYTES, unsplit + " bytes");
    RegionCompilation split = TestStages.compile(region);
    assertTrue(split.stage.partition.runs().size() > analyzed.partition.runs().size());
    byte[] dense =
        StageBytecodeEmitter.emit(split.ir, split.stage.partition, split.key.className(), true);
    assertEquals(dense.length, split.classBytes);
    assertTrue(StageCompiler.largestMethod(dense) <= CodegenOptions.SPLIT_METHOD_BYTES);
    Case c = mixed("sum of 24 fallible terms", 41, region);
    for (int n = 0; n < c.batches().size(); n++) {
      RegionHarness.Spec spec =
          new RegionHarness.Spec(c.region(), c.chunks(), List.of(c.batches().get(n)), c.watched());
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, -1, c.parameters());
      assertSameRun(spec, scalar, run(spec, split, c.parameters()), c.name() + " batch " + n);
    }
  }

  /** A literal stays in its slot: the class bytes do not contain its text. */
  @Test
  void aHostileLiteralNeverEntersTheClassBytes() {
    ExpressionStageRegion region =
        region(filter(1, call("EQUALS", s(), string(StageBytecodeEmitterTest.HOSTILE)), 0));
    RegionCompilation analyzed = RegionCompilation.analyze(null, region);
    byte[] bytes =
        StageBytecodeEmitter.emit(analyzed.ir, analyzed.partition, "Stage_hostile", true);
    String text = new String(bytes, StandardCharsets.ISO_8859_1);
    assertFalse(text.contains(StageBytecodeEmitterTest.HOSTILE), "literal text in the class bytes");
    assertFalse(text.contains("System"), "literal text in the class bytes");
  }

  /** Spec scenario "Unresolvable definition fails the region": the region falls back. */
  @Test
  void anUnresolvableDefinitionFailsTheRegionWithEmitFailed() {
    ExpressionDescription.Function real = call("LESS_THAN", x(), int64(100));
    KernelDescriptor kernel = real.kernel();
    KernelDescriptor missing =
        new KernelDescriptor(
            kernel.implementation(),
            new KernelMethod(kernel.definition().owner(), "lessThanInt64Missing"),
            kernel.inputTypes(),
            kernel.outputType(),
            kernel.nullRule(),
            kernel.errorBehavior(),
            kernel.sideEffect(),
            kernel.capability(),
            kernel.costPerRow(),
            kernel.kernelVersion(),
            kernel.kernelAbiVersion(),
            kernel.unfusableReason(),
            kernel.nativeSource(),
            kernel.constants());
    ExpressionStageRegion region =
        region(
            filter(
                1,
                new ExpressionDescription.Function(
                    real.overload(), missing, real.children(), real.type(), real.source()),
                0));
    RegionCompilation analyzed = RegionCompilation.analyze(null, region);
    assertTrue(analyzed.eligible(), String.valueOf(analyzed.analysisDetail));
    StageCompiler.Outcome outcome =
        StageCompiler.compile(
            analyzed.ir, analyzed.partition, "Stage_missing", CodegenOptions.HUGE_METHOD_LIMIT);
    assertNull(outcome.factory());
    assertEquals(FallbackReason.EMIT_FAILED, outcome.failure());
    assertTrue(outcome.detail().contains("lessThanInt64Missing"), outcome.detail());
  }

  // -----------------------------------------------------------------------------------------
  // The harness.

  private static void checkAll(List<Case> cases) {
    for (Case c : cases) {
      check(c);
    }
  }

  /**
   * Compiles the case with the default budget, which keeps the dense loops of these regions, and
   * with a budget only the set-bit loop fits, and runs every batch on both stages and on the scalar
   * evaluators.
   */
  private static void check(Case c) {
    RegionCompilation dense = TestStages.compile(c.region());
    RegionCompilation setBit = setBitOnly(c);
    for (int n = 0; n < c.batches().size(); n++) {
      RegionHarness.Spec spec =
          new RegionHarness.Spec(c.region(), c.chunks(), List.of(c.batches().get(n)), c.watched());
      String label = c.name() + " batch " + n;
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, -1, c.parameters());
      assertSameRun(spec, scalar, run(spec, dense, c.parameters()), label);
      assertSameRun(spec, scalar, run(spec, setBit, c.parameters()), label + " set-bit only");
    }
  }

  /**
   * The case compiled under a budget its dense class exceeds and its set-bit-only class fits, so
   * the compiler emits it again with the set-bit loop only.
   */
  private static RegionCompilation setBitOnly(Case c) {
    RegionCompilation analyzed = RegionCompilation.analyze(null, c.region());
    int dense =
        StageCompiler.largestMethod(
            StageBytecodeEmitter.emit(analyzed.ir, analyzed.partition, "Stage_dense", true));
    int setBit =
        StageCompiler.largestMethod(
            StageBytecodeEmitter.emit(analyzed.ir, analyzed.partition, "Stage_setbit", false));
    CodegenOptions options = withBudget(setBit);
    RegionCompilation compiled = TestStages.compile(c.region(), options);
    if (setBit < dense) {
      assertEquals(
          setBit,
          StageCompiler.largestMethod(
              StageBytecodeEmitter.emit(compiled.ir, compiled.partition, "Stage_check", false)));
    }
    assertTrue(compiled.classBytes > 0, c.name());
    return compiled;
  }

  private static CodegenOptions withBudget(int maxMethodBytes) {
    CodegenOptions defaults = CodegenOptions.defaults();
    return new CodegenOptions(
        defaults.mode(),
        defaults.tieredThreshold(),
        defaults.cacheCapacity(),
        maxMethodBytes,
        defaults.compileTimeout(),
        defaults.verify(),
        defaults.fault(),
        defaults.adaptiveTimeBudget(),
        defaults.compileThreads(),
        defaults.compileQueueCapacity(),
        defaults.warmUp(),
        defaults.stageSeed());
  }

  private static RegionHarness.Run run(
      RegionHarness.Spec spec, RegionCompilation compilation, ExecutionParameters parameters) {
    return RegionHarness.run(spec, TestStages.bind(compilation), 1, -1, parameters);
  }

  private static void assertSameRun(
      RegionHarness.Spec spec, RegionHarness.Run expected, RegionHarness.Run actual, String label) {
    if (expected.failure() == null) {
      assertNull(actual.failure(), () -> label + ": " + actual.failure());
    } else {
      assertNotNull(actual.failure(), () -> label + ": scalar failed with " + expected.failure());
      assertEquals(expected.failure().getMessage(), actual.failure().getMessage(), label);
      if (expected.failure().getCause() instanceof ExpressionEvaluationException want) {
        ExpressionEvaluationException got =
            assertInstanceOf(ExpressionEvaluationException.class, actual.failure().getCause());
        assertEquals(want.row(), got.row(), label + " first error row");
        assertEquals(want.getMessage(), got.getMessage(), label + " first error");
      }
    }
    assertEquals(expected.snapshots(), actual.snapshots(), label);
    if (actual.failure() != null) {
      // A failing batch publishes nothing; the scalar operators counted its rows before failing.
      assertEquals(0, actual.outstandingBytes(), label);
      return;
    }
    for (int operator : spec.region().operatorIds()) {
      for (QueryProfile.Metric metric : GeneratedRegionStateTest.COMPARED) {
        assertEquals(
            expected.profile().get(metric, operator),
            actual.profile().get(metric, operator),
            label + ": " + metric + " of #" + operator);
      }
    }
    assertEquals(
        spec.batches().size(),
        actual
            .profile()
            .get(QueryProfile.Metric.GENERATED_BATCHES, spec.region().operatorIds().getFirst()),
        label + " runs generated");
    assertEquals(0, actual.outstandingBytes(), label);
    assertEquals(0, actual.outstandingLeases(), label);
  }
}
