package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 123: native value text of {@code INT128}, {@code UINT128} and decimals of every physical
 * width, as {@code Int128_t::toString}, {@code UInt128_t::toString} and {@code insertDecimalPoint}
 * give it.
 */
class NativeValueTextExactTest {

  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 30, new MemoryMetrics());

  @Test
  void exactNumericValuesRenderAsNative() {
    BigInteger two127 = BigInteger.ONE.shiftLeft(127);
    assertEquals(
        Arrays.asList("-170141183460469231731687303715884105728", "18446744073709551616", ""),
        render(
            LogicalType.of(LogicalTypeId.INT128),
            Arrays.asList(two127.negate(), BigInteger.ONE.shiftLeft(64), null)));
    assertEquals(
        List.of("340282366920938463463374607431768211455", "0"),
        render(
            LogicalType.of(LogicalTypeId.UINT128),
            List.of(BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE), BigInteger.ZERO)));
    assertEquals(
        List.of("-99.99", "0.05", "0.00"), render(LogicalType.decimal(4, 2), values(-9999, 5, 0)));
    assertEquals(
        List.of("-1", "999999999"), render(LogicalType.decimal(9, 0), values(-1, 999_999_999)));
    assertEquals(
        List.of("-0.005", "123456789012345.678"),
        render(LogicalType.decimal(18, 3), values(-5, 123_456_789_012_345_678L)));
    assertEquals(
        List.of("-9999999999999999999999999999.9999999999", "0.0000000001"),
        render(
            LogicalType.decimal(38, 10),
            List.of(BigInteger.TEN.pow(38).subtract(BigInteger.ONE).negate(), BigInteger.ONE)));
  }

  private static List<BigInteger> values(long... values) {
    List<BigInteger> out = new ArrayList<>();
    for (long value : values) {
      out.add(BigInteger.valueOf(value));
    }
    return out;
  }

  /** The native text of each of {@code values} (null for SQL NULL) in a vector of {@code type}. */
  private static List<String> render(LogicalType type, List<BigInteger> values) {
    int width = type.physicalType().width();
    List<String> out = new ArrayList<>();
    try (MemoryScope scope = MemoryScope.create("native-value-text", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(values.size(), GOVERNOR, scope);
      try (ValueVector vector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(width, true), values.size(), state, GOVERNOR, scope)) {
        for (int row = 0; row < values.size(); row++) {
          BigInteger value = values.get(row);
          if (value == null) {
            vector.setNull(row);
            continue;
          }
          switch (width) {
            case 16 -> vector.setInt128(row, value.longValue(), value.shiftRight(64).longValue());
            case 8 -> vector.setLong(row, value.longValue());
            case 4 -> vector.setInt(row, value.intValue());
            default -> vector.setShort(row, value.shortValue());
          }
        }
        vector.setBaseAndCount(0, values.size());
        for (int row = 0; row < values.size(); row++) {
          out.add(NativeValueText.render(vector.view(), row, type));
        }
      } finally {
        state.close();
      }
    }
    return out;
  }
}
