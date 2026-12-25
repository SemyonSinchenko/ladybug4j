package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.X87;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code SUM}, {@code AVG}, {@code MIN} and {@code MAX} over the unsigned and 128-bit types through
 * the vector update, merge, {@code DISTINCT} and write paths: native's values for the typed lists
 * of the pipeline fixture ({@code aggregateEdgeValues.typedValues}), native's overflow messages in
 * processing order, and the hash-aggregate delta scenarios.
 */
class ExactAggregatesTest {

  private static final int CAPACITY = 64;
  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_127 = BigInteger.ONE.shiftLeft(127);
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;
  private final List<ValueVector> vectors = new ArrayList<>();

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("exact aggregates", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() {
    for (ValueVector vector : vectors) {
      vector.close();
    }
    state.close();
    scope.close();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> edges() {
    String root = System.getProperty("ladybug4j.rootDir");
    Path base = root == null ? Path.of("..").toAbsolutePath().normalize() : Path.of(root);
    Map<String, Object> manifest =
        (Map<String, Object>)
            BinderOracleRecords.MiniJson.parse(
                base.resolve("fixtures/native-v49/pipeline/pipeline-fixture-manifest.json"));
    return (Map<String, Object>) manifest.get("aggregateEdgeValues");
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyNativeTypedEdgeValueMatches() {
    List<Map<String, Object>> values = (List<Map<String, Object>>) edges().get("typedValues");
    assertEquals(7, values.size());
    for (Map<String, Object> entry : values) {
      String name = (String) entry.get("name");
      PhysicalTypeId type = PhysicalTypeId.valueOf((String) entry.get("type"));
      List<BigInteger> inputs =
          ((List<String>) entry.get("inputs")).stream().map(BigInteger::new).toList();
      ValueVector argument = vector(type, inputs);
      assertEquals(entry.get("sum"), sumText(run(AggregateKind.SUM, type, argument)), name);
      assertEquals(
          entry.get("avgBits"),
          String.format(
              "%016x",
              Double.doubleToRawLongBits(
                  result(run(AggregateKind.AVG, type, argument)).getDouble(0))),
          name + " avg");
      assertEquals(
          entry.get("count"), Long.toString(count(run(AggregateKind.COUNT, type, argument))), name);
      assertEquals(
          entry.get("min"), integerText(type, run(AggregateKind.MIN, type, argument)), name);
      assertEquals(
          entry.get("max"), integerText(type, run(AggregateKind.MAX, type, argument)), name);
    }
  }

  /**
   * Native's overflow messages in processing order; native wraps {@code (2^128 − 1) + (2^128 − 1)},
   * which Ladybug4j fails like every other {@code UINT128} overflow (the beyond-native rule).
   */
  @Test
  @SuppressWarnings("unchecked")
  void everyNativeTypedOverflowFailsWithNativesMessage() {
    List<Map<String, Object>> overflows = (List<Map<String, Object>>) edges().get("typedOverflows");
    assertEquals(3, overflows.size());
    for (Map<String, Object> entry : overflows) {
      PhysicalTypeId type = PhysicalTypeId.valueOf((String) entry.get("type"));
      List<BigInteger> inputs =
          ((List<String>) entry.get("inputs")).stream().map(BigInteger::new).toList();
      ValueVector argument = vector(type, inputs);
      AggregateOverflowException failure =
          assertThrows(
              AggregateOverflowException.class, () -> run(AggregateKind.SUM, type, argument));
      String name = (String) entry.get("name");
      if (entry.containsKey("error")) {
        assertSameOutcome((String) entry.get("error"), failure.getMessage(), name);
      } else {
        assertEquals(AggregateOverflowException.UINT128_ADD, failure.getMessage(), name);
      }
    }
  }

  /** Spec scenario "Unsigned sums". */
  @Test
  void unsignedSums() {
    BigInteger max64 = TWO_64.subtract(BigInteger.ONE);
    Area sum =
        run(
            AggregateKind.SUM,
            PhysicalTypeId.UINT64,
            vector(PhysicalTypeId.UINT64, List.of(max64, max64, max64)));
    assertEquals(max64.multiply(BigInteger.valueOf(3)).toString(), sumText(sum));
    // A batch total of unsigned narrow values is added unsigned: no sign appears at 2^127.
    Area wide =
        run(
            AggregateKind.SUM,
            PhysicalTypeId.UINT128,
            vector(PhysicalTypeId.UINT128, List.of(TWO_127, TWO_127.subtract(BigInteger.ONE))));
    assertEquals(TWO_128.subtract(BigInteger.ONE).toString(), sumText(wide));
    AggregateOverflowException failure =
        assertThrows(
            AggregateOverflowException.class,
            () ->
                run(
                    AggregateKind.SUM,
                    PhysicalTypeId.UINT128,
                    vector(PhysicalTypeId.UINT128, List.of(TWO_127, TWO_127))));
    assertEquals(AggregateOverflowException.UINT128_ADD, failure.getMessage());
  }

  /** Spec scenario "Sum overflow" with a 128-bit input: the multiplicity product is checked. */
  @Test
  void aMultiplicityProductBeyondTheRangeFails() {
    BigInteger big = TWO_127.shiftRight(1);
    for (PhysicalTypeId type : List.of(PhysicalTypeId.INT128, PhysicalTypeId.UINT128)) {
      ValueVector argument = vector(type, List.of(big));
      Area area = new Area(AggregateKind.SUM, type);
      long multiplicity = type == PhysicalTypeId.INT128 ? 2 : 4;
      AggregateOverflowException failure =
          assertThrows(
              AggregateOverflowException.class,
              () ->
                  area.function.updateEach(
                      area.entries, 1, argument.view(), new int[] {0}, multiplicity));
      assertEquals(
          type == PhysicalTypeId.INT128
              ? AggregateOverflowException.INT128_ADD
              : AggregateOverflowException.UINT128_ADD,
          failure.getMessage());
    }
    // Multiplicity 3 of 2^125 stays inside both ranges.
    Area fits = new Area(AggregateKind.SUM, PhysicalTypeId.INT128);
    ValueVector argument = vector(PhysicalTypeId.INT128, List.of(big.shiftRight(1)));
    fits.function.updateEach(fits.entries, 1, argument.view(), new int[] {0}, 3);
    assertEquals(big.shiftRight(1).multiply(BigInteger.valueOf(3)).toString(), sumText(fits));
  }

  /** Spec scenario "128-bit ordering", through update, merge and the DISTINCT path. */
  @Test
  void minAndMaxOrderOneHundredTwentyEightBitValues() {
    List<BigInteger> signed = List.of(BigInteger.ONE.negate(), TWO_64, TWO_127.negate());
    List<BigInteger> unsigned = List.of(BigInteger.ONE, TWO_127, TWO_64);
    assertEquals(
        TWO_127.negate().toString(),
        integerText(
            PhysicalTypeId.INT128,
            run(AggregateKind.MIN, PhysicalTypeId.INT128, vector(PhysicalTypeId.INT128, signed))));
    assertEquals(
        TWO_64.toString(),
        integerText(
            PhysicalTypeId.INT128,
            run(AggregateKind.MAX, PhysicalTypeId.INT128, vector(PhysicalTypeId.INT128, signed))));
    assertEquals(
        "1",
        integerText(
            PhysicalTypeId.UINT128,
            run(
                AggregateKind.MIN,
                PhysicalTypeId.UINT128,
                vector(PhysicalTypeId.UINT128, unsigned))));
    assertEquals(
        TWO_127.toString(),
        integerText(
            PhysicalTypeId.UINT128,
            run(
                AggregateKind.MAX,
                PhysicalTypeId.UINT128,
                vector(PhysicalTypeId.UINT128, unsigned))));
    // Merging two partial states, and adding distinct values one by one, give the same results.
    for (AggregateKind kind : List.of(AggregateKind.MIN, AggregateKind.MAX, AggregateKind.SUM)) {
      Area merged = new Area(kind, PhysicalTypeId.UINT128);
      Area distinct = new Area(kind, PhysicalTypeId.UINT128);
      for (BigInteger value : unsigned) {
        Area single =
            run(kind, PhysicalTypeId.UINT128, vector(PhysicalTypeId.UINT128, List.of(value)));
        merged.function.combine(merged.entries, 0, single.entries, 0);
        distinct.function.addInt128(
            distinct.entries, 0, value.longValue(), value.shiftRight(64).longValue());
      }
      Area whole = run(kind, PhysicalTypeId.UINT128, vector(PhysicalTypeId.UINT128, unsigned));
      assertEquals(
          integerText(PhysicalTypeId.UINT128, whole),
          integerText(PhysicalTypeId.UINT128, merged),
          kind + " merge");
      assertEquals(
          integerText(PhysicalTypeId.UINT128, whole),
          integerText(PhysicalTypeId.UINT128, distinct),
          kind + " distinct");
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers

  /** One aggregate over one entry, with its own heap state area. */
  private static final class Area {
    final AggregateFunction function;
    final AggregateEntries entries = new AggregateEntries(CAPACITY);

    Area(AggregateKind kind, PhysicalTypeId argument) {
      this.function = new AggregateFunction(kind, argument, 0);
      entries.set(0, MemorySegment.ofArray(new byte[function.stateBytes()]), 0, 1, 0, null);
    }
  }

  /** Adds the argument's rows one by one, in order, as one worker in native's processing order. */
  private static Area run(AggregateKind kind, PhysicalTypeId type, ValueVector argument) {
    Area area = new Area(kind, type);
    for (int row = 0; row < argument.view().count(); row++) {
      area.function.updateEach(area.entries, 1, argument.view(), new int[] {row}, 1);
    }
    return area;
  }

  private ValueVector vector(PhysicalTypeId type, List<BigInteger> values) {
    ValueVector vector =
        ValueVector.allocate(VectorLayout.forPhysicalType(type), CAPACITY, state, governor, scope);
    vectors.add(vector);
    for (int row = 0; row < values.size(); row++) {
      BigInteger value = values.get(row);
      switch (type.width()) {
        case 16 -> vector.setInt128(row, value.longValue(), value.shiftRight(64).longValue());
        case 8 -> vector.setLong(row, value.longValue());
        case 4 -> vector.setInt(row, value.intValue());
        case 2 -> vector.setShort(row, value.shortValue());
        default -> vector.setByte(row, value.byteValue());
      }
    }
    vector.setBaseAndCount(0, values.size());
    return vector;
  }

  /** The written result of entry 0, in a fresh one-row view of the result's layout. */
  private VectorView result(Area area) {
    PhysicalTypeId resultType =
        switch (area.function.kind()) {
          case COUNT_STAR, COUNT -> PhysicalTypeId.INT64;
          case SUM -> PhysicalTypeId.INT128;
          case AVG -> PhysicalTypeId.DOUBLE;
          case MIN, MAX -> area.function.argument();
          case PLUGIN -> throw new IllegalStateException("no plugin aggregate here");
        };
    ValueVector out =
        ValueVector.allocate(
            VectorLayout.forPhysicalType(resultType), CAPACITY, state, governor, scope);
    vectors.add(out);
    out.setBaseAndCount(0, 1);
    VectorView view = out.openWriteView(0, 1);
    area.function.write(area.entries, 0, view, 0, new X87());
    assertTrue(view.isValid(0), "a result over at least one value is valid");
    return view;
  }

  private long count(Area area) {
    return result(area).getLong(0);
  }

  /** A sum as native prints it: unsigned for a sum over an unsigned type. */
  private String sumText(Area area) {
    VectorView view = result(area);
    BigInteger words = words(view.int128Low(0), view.int128High(0));
    boolean unsigned = area.function.argument().name().startsWith("UINT");
    return (unsigned && words.signum() < 0 ? words.add(TWO_128) : words).toString();
  }

  /** A MIN or MAX of {@code type} as native prints it. */
  private String integerText(PhysicalTypeId type, Area area) {
    VectorView view = result(area);
    BigInteger value =
        switch (type.width()) {
          case 16 -> words(view.int128Low(0), view.int128High(0));
          case 8 -> BigInteger.valueOf(view.getLong(0));
          case 4 -> BigInteger.valueOf(view.getInt(0));
          case 2 -> BigInteger.valueOf(view.getShort(0));
          default -> BigInteger.valueOf(view.getByte(0));
        };
    boolean unsigned = type.name().startsWith("UINT");
    return (unsigned && value.signum() < 0
            ? value.add(BigInteger.ONE.shiftLeft(8 * type.width()))
            : value)
        .toString();
  }

  private static BigInteger words(long low, long high) {
    return BigInteger.valueOf(high).shiftLeft(64).add(new BigInteger(Long.toUnsignedString(low)));
  }
}
