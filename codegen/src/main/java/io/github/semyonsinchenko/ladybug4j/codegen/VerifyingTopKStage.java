package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.BooleanValues;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.processor.OrderKeySchema;
import io.github.semyonsinchenko.ladybug4j.processor.TopKStage;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

/**
 * A generated top-k stage in verification mode or under the injected wrong result (change 136,
 * design D7). After the generated encode, the wrong-result fault flips one byte of the first
 * record, and verification encodes the batch again through the interpreted value-form encoders into
 * worker scratch and compares every record's key bytes; the pre-filter's kept rows are compared
 * with the interpreted pre-filter's over a copy of the positions. The first difference fails with
 * the operator's name.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); its heap scratch grows with the largest batch.
 */
final class VerifyingTopKStage implements TopKStage {

  private final TopKStage generated;
  private final TopKIR ir;
  private final String operator;
  private final boolean verify;
  private final boolean fault;
  private byte[] records = new byte[0];
  private int[] positions = new int[0];

  VerifyingTopKStage(
      TopKStage generated, TopKIR ir, String operator, boolean verify, boolean fault) {
    this.generated = generated;
    this.ir = ir;
    this.operator = operator;
    this.verify = verify;
    this.fault = fault;
  }

  @Override
  public int keepFirstKeysAtMost(
      VectorView view, int[] rows, int count, MemorySegment run, long boundaryAt) {
    if (verify) {
      positions = positions.length >= count ? positions : new int[count];
      System.arraycopy(rows, 0, positions, 0, count);
    }
    int kept = generated.keepFirstKeysAtMost(view, rows, count, run, boundaryAt);
    if (!verify) {
      return kept;
    }
    OrderKeySchema.OrderKey key = ir.keys().getFirst();
    int expected =
        FixedWidthValues.keepOrderKeysAtMost(
            key.form(),
            key.unsigned(),
            key.floating(),
            view,
            positions,
            count,
            run,
            boundaryAt,
            key.descending());
    if (expected != kept || Arrays.mismatch(rows, 0, kept, positions, 0, expected) >= 0) {
      throw new CodegenVerificationException(
          operator
              + ": the generated pre-filter kept "
              + kept
              + " of "
              + count
              + " rows, the interpreted pre-filter "
              + expected);
    }
    return kept;
  }

  @Override
  public void encode(
      VectorView[] views, int[][] keyRows, int count, MemorySegment run, long first) {
    generated.encode(views, keyRows, count, run, first);
    long stride = ir.recordBytes();
    if (fault && count > 0) {
      long at = first * stride + 1;
      run.set(ValueLayout.JAVA_BYTE, at, (byte) (run.get(ValueLayout.JAVA_BYTE, at) ^ 1));
    }
    if (!verify) {
      return;
    }
    long bytes = Math.multiplyExact(stride, (long) count);
    if (records.length < bytes) {
      records = new byte[Math.toIntExact(bytes)];
    }
    MemorySegment scratch = MemorySegment.ofArray(records);
    for (int k = 0; k < views.length; k++) {
      OrderKeySchema.OrderKey key = ir.keys().get(k);
      encode(key, views[k], keyRows[k], count, scratch, key.offset(), stride);
    }
    long keyBytes = stride - 8;
    for (int i = 0; i < count; i++) {
      long at = (first + i) * stride;
      if (MemorySegment.mismatch(run, at, at + keyBytes, scratch, i * stride, i * stride + keyBytes)
          >= 0) {
        throw new CodegenVerificationException(
            operator
                + ": the generated encoding of record "
                + (first + i)
                + " differs from the interpreted encoding");
      }
    }
  }

  /** The interpreted encoding of one key, as {@code OrderKeys.encode} dispatches it. */
  private static void encode(
      OrderKeySchema.OrderKey key,
      VectorView view,
      int[] rows,
      int count,
      MemorySegment records,
      long at,
      long stride) {
    boolean desc = key.descending();
    switch (key.form()) {
      case BOOLEAN -> BooleanValues.encodeOrderKeys(view, rows, count, records, at, stride, desc);
      case UTF8 -> Utf8Values.encodeOrderKeys(view, rows, count, records, at, stride, desc);
      case FIXED_16 -> {
        if (key.interval()) {
          FixedWidthValues.encodeIntervalOrderKeys(view, rows, count, records, at, stride, desc);
        } else {
          FixedWidthValues.encodeOrderKeys(
              key.form(), key.unsigned(), view, rows, count, records, at, stride, desc);
        }
      }
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8 -> {
        if (key.floating()) {
          FixedWidthValues.encodeFloatingOrderKeys(
              key.form(), view, rows, count, records, at, stride, desc);
        } else {
          FixedWidthValues.encodeOrderKeys(
              key.form(), key.unsigned(), view, rows, count, records, at, stride, desc);
        }
      }
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalStateException("no order key for " + key.form());
    }
  }

  @Override
  public void close() {
    generated.close();
  }
}
