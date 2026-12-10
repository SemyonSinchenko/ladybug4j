package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.util.HexFormat;
import java.util.List;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.FixedSizeBinaryVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.IntervalMonthDayNanoVector;
import org.apache.arrow.vector.LargeVarBinaryVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeStampVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.UInt2Vector;
import org.apache.arrow.vector.UInt4Vector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.StructVector;

/**
 * The order-sensitive and order-insensitive checksums of one result, over the logical values of its
 * imported Arrow batches (design D6 of change 102). Each value maps to a 64-bit word; a row hash
 * folds its columns' words in column order; the ordered checksum folds row hashes in row order and
 * the unordered checksum sums them. The definition depends only on logical values, so batch
 * boundaries, slicing, and offset width do not change it, and a runner of another engine can
 * reproduce it from the committed test vectors.
 *
 * <p>Lifetime: one per worker, {@link #reset()} before each execution. The row-hash scratch grows
 * geometrically and is reused, so a steady-state batch allocates nothing.
 */
final class ResultChecksum {

  static final long K = 0x9e3779b97f4a7c15L;
  static final long NULL_WORD = 0x6e756c6c6e756c6cL;
  static final long CANONICAL_NAN = 0x7ff8000000000000L;
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  private static final boolean[] NO_DECIMALS = new boolean[0];

  private long[] rowHashes = new long[1024];
  // Per column, whether it is a logical DECIMAL; INT128 and DECIMAL(38, 0) share decimal128(38, 0).
  private boolean[] decimalColumns = NO_DECIMALS;
  private long rows;
  private long ordered = K;
  private long unordered;

  /** Starts a new result without decimal columns. */
  void reset() {
    reset(NO_DECIMALS);
  }

  /**
   * Starts a new result whose column {@code c} is a logical {@code DECIMAL} when {@code
   * decimalColumns[c]} is set; a {@code decimal128} column past its end is an {@code INT128}.
   */
  void reset(boolean[] decimalColumns) {
    this.decimalColumns = decimalColumns;
    rows = 0;
    ordered = K;
    unordered = 0;
  }

  long rows() {
    return rows;
  }

  long ordered() {
    return ordered;
  }

  long unordered() {
    return unordered;
  }

  /** Adds the rows of the batch {@code root} holds, after the rows added so far. */
  void add(VectorSchemaRoot root) {
    int count = root.getRowCount();
    if (rowHashes.length < count) {
      rowHashes = new long[Math.max(count, rowHashes.length * 2)];
    }
    long[] hashes = rowHashes;
    for (int row = 0; row < count; row++) {
      hashes[row] = K;
    }
    List<FieldVector> vectors = root.getFieldVectors();
    for (int c = 0; c < vectors.size(); c++) {
      addColumn(vectors.get(c), c < decimalColumns.length && decimalColumns[c], hashes, count);
    }
    long s = ordered;
    long u = unordered;
    for (int row = 0; row < count; row++) {
      long r = hashes[row];
      s = mix(s ^ r) + K;
      u += r;
    }
    ordered = s;
    unordered = u;
    rows += count;
  }

  /** Folds the words of {@code vector}'s first {@code count} values into {@code hashes}. */
  private static void addColumn(FieldVector vector, boolean decimal, long[] hashes, int count) {
    switch (vector) {
      case BigIntVector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getLong((long) i * 8));
        }
      }
      case IntVector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getInt((long) i * 4));
        }
      }
      case SmallIntVector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getShort((long) i * 2));
        }
      }
      case TinyIntVector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getByte(i));
        }
      }
      case UInt8Vector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getLong((long) i * 8));
        }
      }
      case UInt4Vector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getInt((long) i * 4) & 0xFFFF_FFFFL);
        }
      }
      case UInt2Vector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getShort((long) i * 2) & 0xFFFFL);
        }
      }
      case UInt1Vector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getByte(i) & 0xFFL);
        }
      }
      case DecimalVector v -> {
        // INT128 crosses as decimal128(38, 0) and DECIMAL(p, s) as decimal128(p, s): the scaled
        // integer in two little-endian 64-bit halves, low first. A decimal's word mixes its scale
        // in, as the native runner's does.
        ArrowBuf data = v.getDataBuffer();
        long scale = v.getScale();
        for (int i = 0; i < count; i++) {
          long word = NULL_WORD;
          if (!v.isNull(i)) {
            long low = data.getLong((long) i * 16);
            long high = data.getLong((long) i * 16 + 8);
            word = mix(low ^ mix(high));
            if (decimal) {
              word = mix(word ^ scale);
            }
          }
          fold(hashes, i, word);
        }
      }
      case Float8Vector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : doubleWord(data.getDouble((long) i * 8)));
        }
      }
      case Float4Vector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : doubleWord(data.getFloat((long) i * 4)));
        }
      }
      case TimeStampVector v -> {
        // Every timestamp type crosses as its stored int64 count in the type's unit.
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getLong((long) i * 8));
        }
      }
      case IntervalMonthDayNanoVector v -> {
        // The native runner's word over months, days and microseconds; export wrote the micros
        // times 1000, so the division is exact.
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          long word = NULL_WORD;
          if (!v.isNull(i)) {
            long at = (long) i * IntervalMonthDayNanoVector.TYPE_WIDTH;
            long months = data.getInt(at);
            long days = data.getInt(at + 4);
            long micros = data.getLong(at + 8) / 1000;
            word = mix(months ^ mix(days ^ mix(micros)));
          }
          fold(hashes, i, word);
        }
      }
      case DateDayVector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : data.getInt((long) i * 4));
        }
      }
      case BitVector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          fold(hashes, i, v.isNull(i) ? NULL_WORD : BitVectorHelper.get(data, i));
        }
      }
      case LargeVarCharVector v -> {
        ArrowBuf offsets = v.getOffsetBuffer();
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          long word = NULL_WORD;
          if (!v.isNull(i)) {
            long start = offsets.getLong((long) i * 8);
            long end = offsets.getLong((long) i * 8 + 8);
            long fnv = FNV_OFFSET_BASIS;
            for (long at = start; at < end; at++) {
              fnv = (fnv ^ (data.getByte(at) & 0xFF)) * FNV_PRIME;
            }
            word = mix(fnv ^ (end - start));
          }
          fold(hashes, i, word);
        }
      }
      // BLOB: its bytes, as a STRING's (change 158).
      case LargeVarBinaryVector v -> {
        ArrowBuf offsets = v.getOffsetBuffer();
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          long word = NULL_WORD;
          if (!v.isNull(i)) {
            long start = offsets.getLong((long) i * 8);
            long end = offsets.getLong((long) i * 8 + 8);
            long fnv = FNV_OFFSET_BASIS;
            for (long at = start; at < end; at++) {
              fnv = (fnv ^ (data.getByte(at) & 0xFF)) * FNV_PRIME;
            }
            word = mix(fnv ^ (end - start));
          }
          fold(hashes, i, word);
        }
      }
      // UUID: arrow.uuid's 16 big-endian bytes as one unsigned 128-bit value, as an INT128's word.
      case FixedSizeBinaryVector v -> {
        ArrowBuf data = v.getDataBuffer();
        for (int i = 0; i < count; i++) {
          long word = NULL_WORD;
          if (!v.isNull(i)) {
            long high = Long.reverseBytes(data.getLong((long) i * 16));
            long low = Long.reverseBytes(data.getLong((long) i * 16 + 8));
            word = mix(low ^ mix(high));
          }
          fold(hashes, i, word);
        }
      }
      case StructVector v -> {
        // INTERNAL_ID: a struct of the int64 children offset and table.
        ArrowBuf offsets = ((BigIntVector) v.getChild("offset")).getDataBuffer();
        ArrowBuf tables = ((BigIntVector) v.getChild("table")).getDataBuffer();
        for (int i = 0; i < count; i++) {
          long word = NULL_WORD;
          if (!v.isNull(i)) {
            word = mix(offsets.getLong((long) i * 8) ^ mix(tables.getLong((long) i * 8)));
          }
          fold(hashes, i, word);
        }
      }
      default ->
          throw new IllegalStateException(
              "column '"
                  + vector.getName()
                  + "' has an unexpected Arrow type "
                  + vector.getField());
    }
  }

  private static void fold(long[] hashes, int row, long word) {
    hashes[row] = mix(hashes[row] ^ word) + K;
  }

  private static long doubleWord(double value) {
    return Double.isNaN(value) ? CANONICAL_NAN : Double.doubleToRawLongBits(value);
  }

  /** The SplitMix64 finalizer. */
  static long mix(long z) {
    z ^= z >>> 30;
    z *= 0xbf58476d1ce4e5b9L;
    z ^= z >>> 27;
    z *= 0x94d049bb133111ebL;
    z ^= z >>> 31;
    return z;
  }

  /** {@code value} as 16 lowercase hex digits. */
  static String hex(long value) {
    return HexFormat.of().toHexDigits(value);
  }
}
