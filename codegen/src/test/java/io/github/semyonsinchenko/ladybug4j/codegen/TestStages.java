package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Compiles hand-built regions and generates seeded harness batches. */
final class TestStages {

  private TestStages() {}

  /** The analyzed region, compiled with default options. */
  static RegionCompilation compile(ExpressionStageRegion region) {
    return compile(region, CodegenOptions.defaults());
  }

  static RegionCompilation compile(ExpressionStageRegion region, CodegenOptions options) {
    RegionCompilation compilation = RegionCompilation.analyze(null, region);
    compilation.compile(new StageCache(16), options);
    if (!compilation.generated()) {
      throw new AssertionError(
          "region was not generated: "
              + compilation.fallback()
              + " "
              + compilation.analysisDetail
              + " "
              + compilation.compileDetail);
    }
    return compilation;
  }

  static StageBindings bind(RegionCompilation compilation) {
    return new StageBindings(
        Map.of(compilation.region.operatorIds().getFirst(), compilation.stage));
  }

  /** Seeded column values of one logical type, with {@code nullPercent} nulls. */
  static Object[] values(Random random, LogicalTypeId type, int rows, int nullPercent) {
    Object[] values = new Object[rows];
    for (int row = 0; row < rows; row++) {
      if (random.nextInt(100) < nullPercent) {
        continue;
      }
      values[row] =
          switch (type) {
            case INT64 ->
                switch (random.nextInt(20)) {
                  case 0 -> Long.MIN_VALUE;
                  case 1 -> Long.MAX_VALUE;
                  default -> (long) random.nextInt(2000) - 500;
                };
            case DATE -> random.nextInt(2000) - 500;
            // Integer widths (change 121), with their extremes; unsigned values as bit patterns.
            case INT32, UINT32 ->
                switch (random.nextInt(20)) {
                  case 0 -> Integer.MIN_VALUE;
                  case 1 -> Integer.MAX_VALUE;
                  default -> random.nextInt(2000) - 500;
                };
            case INT16, UINT16 -> (short) (random.nextInt(1 << 16) - (1 << 15));
            case INT8, UINT8 -> (byte) (random.nextInt(1 << 8) - (1 << 7));
            case UINT64 ->
                switch (random.nextInt(20)) {
                  case 0 -> -1L;
                  case 1 -> Long.MIN_VALUE;
                  default -> (long) random.nextInt(2000);
                };
            // Floating values (change 122) with NaN of both signs, signed zeros, infinities and a
            // subnormal now and then.
            case DOUBLE -> DOUBLES[random.nextInt(DOUBLES.length)];
            case FLOAT -> (float) (double) DOUBLES[random.nextInt(DOUBLES.length)];
            // 128-bit values (change 123): carries between the words, both signs, and the extremes.
            case INTERVAL ->
                new Int128(
                    IntervalMath.word0(random.nextInt(25) - 12, random.nextInt(61) - 30),
                    (random.nextInt(49) - 24) * 3_600_000_000L);
            case INT128, UINT128 ->
                switch (random.nextInt(8)) {
                  case 0 -> new Int128(-1L, 0L);
                  case 1 -> new Int128(0L, 1L);
                  case 2 -> new Int128(0L, Long.MIN_VALUE);
                  case 3 -> new Int128(-1L, Long.MAX_VALUE);
                  case 4 -> new Int128(-5L, -1L);
                  default -> new Int128(random.nextInt(2000), 0L);
                };
            // Timestamps (change 124): each unit's limits, the edges where a conversion to µs or
            // ns overflows, and small values of both signs with remainders below every unit.
            case TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
                switch (random.nextInt(16)) {
                  case 0 -> Long.MIN_VALUE;
                  case 1 -> Long.MAX_VALUE;
                  case 2 -> (random.nextBoolean() ? 1 : -1) * (Long.MAX_VALUE / 1_000_000L + 1);
                  case 3 -> (random.nextBoolean() ? 1 : -1) * (Long.MAX_VALUE / 1000L + 1);
                  default ->
                      (random.nextInt(9) - 4) * TIMESTAMP_SCALES[random.nextInt(7)]
                          + random.nextInt(3)
                          - 1;
                };
            case BOOL -> random.nextBoolean();
            case STRING -> STRINGS[random.nextInt(STRINGS.length)];
            case INTERNAL_ID -> new long[] {random.nextInt(3), random.nextInt(40)};
            default -> throw new IllegalArgumentException(type.name());
          };
    }
    return values;
  }

  /** Magnitudes around each timestamp unit and a day in µs. */
  static final long[] TIMESTAMP_SCALES = {
    1L, 999L, 1000L, 1001L, 1_000_000L, 86_400_000_000L, 1_577_836_800_000_000L
  };

  /** Ordinary and special floating values; {@code FLOAT} columns take them narrowed. */
  static final Double[] DOUBLES = {
    Double.longBitsToDouble(0xfff8000000000000L),
    Double.longBitsToDouble(0x7ff8000000000000L),
    0.0,
    -0.0,
    Double.POSITIVE_INFINITY,
    Double.NEGATIVE_INFINITY,
    Double.MIN_VALUE,
    1.5,
    -2.5,
    0.1,
    3.0,
    127.25,
    -1e10,
    7.0
  };

  /** Strings with shared prefixes, empty and multibyte values, and parseable and bad dates. */
  static final String[] STRINGS = {
    "",
    "a",
    "ab",
    "abc",
    "Jamaica",
    "Jamaicans",
    "jamaica",
    "zz",
    "é",
    "éa",
    "aé",
    "日本",
    "2010-01-01",
    "1999-12-31",
    "2010-13-01",
    "not a date",
    "x"
  };

  /**
   * A seeded batch over {@code chunks}: an unflat chunk gets {@code rows} rows at {@code base} with
   * a {@code form} selection of about {@code selectedPercent} of them; a flat chunk gets 8 rows at
   * a random selected position.
   */
  static RegionHarness.Batch batch(
      Random random,
      List<RegionHarness.ChunkSpec> chunks,
      int rows,
      int base,
      SelectionForm form,
      int selectedPercent,
      int nullPercent) {
    List<RegionHarness.ChunkBatch> result = new ArrayList<>();
    for (RegionHarness.ChunkSpec chunk : chunks) {
      if (chunk.owned()) {
        continue;
      }
      int chunkRows = chunk.flat() ? 8 : rows;
      Object[][] values = new Object[chunk.types().size()][];
      for (int slot = 0; slot < values.length; slot++) {
        values[slot] =
            chunk.outputSlots().contains(slot)
                ? new Object[chunkRows]
                : values(random, chunk.types().get(slot), chunkRows, nullPercent);
      }
      List<Integer> positions = new ArrayList<>();
      for (int row = 0; row < chunkRows; row++) {
        if (random.nextInt(100) < selectedPercent) {
          positions.add(row);
        }
      }
      if (positions.isEmpty() && chunkRows > 0) {
        positions.add(random.nextInt(chunkRows));
      }
      result.add(
          new RegionHarness.ChunkBatch(
              chunkRows,
              chunk.flat() ? 0 : base,
              form,
              positions.stream().mapToInt(Integer::intValue).toArray(),
              random.nextInt(chunkRows),
              values));
    }
    return new RegionHarness.Batch(result);
  }
}
