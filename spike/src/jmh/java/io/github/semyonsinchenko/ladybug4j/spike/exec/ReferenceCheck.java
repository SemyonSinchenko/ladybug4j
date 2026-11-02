package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Objects;

/** The gate before timing: a variant must equal the row reference on the first batches. */
final class ReferenceCheck {
  private ReferenceCheck() {}

  static void check(Stage stage, Evaluator evaluator, Batch[] batches, Output output, int count) {
    RowReference reference = new RowReference(stage);
    for (int b = 0; b < Math.min(count, batches.length); b++) {
      Batch batch = batches[b];
      RowReference.Result expected;
      EvaluationException expectedError = null;
      try {
        expected = reference.evaluate(batch);
      } catch (EvaluationException error) {
        expected = null;
        expectedError = error;
      }
      int actual;
      try {
        actual = evaluator.run(batch, output);
      } catch (EvaluationException error) {
        if (expectedError == null
            || expectedError.node() != error.node()
            || expectedError.row() != error.row()) {
          throw new IllegalStateException("batch " + b + ": unexpected " + error.getMessage());
        }
        continue;
      }
      if (expectedError != null) {
        throw new IllegalStateException("batch " + b + ": missed " + expectedError.getMessage());
      }
      boolean equal =
          switch (stage.kind()) {
            case FILTER ->
                Arrays.equals(expected.positions(), Arrays.copyOf(output.positions, actual));
            case COUNT -> expected.count() == actual;
            case PROJECT -> projectionEquals(expected, batch, output.column);
          };
      if (!equal) {
        throw new IllegalStateException("batch " + b + " differs from the row reference");
      }
    }
  }

  private static boolean projectionEquals(RowReference.Result expected, Batch batch, Column out) {
    for (int row = 0; row < batch.rowCount; row++) {
      if (!batch.selection.contains(row, batch.rowCount)) {
        continue;
      }
      Object value = expected.values()[row];
      boolean valid = out.noNulls || out.isValid(row);
      Object actual = null;
      if (valid) {
        actual =
            switch (out.type) {
              case DOUBLE -> out.getDouble(row);
              case DEC128 -> RowReference.int128(out.getHigh(row), out.getLow(row));
              default -> BigInteger.valueOf(out.getLong(row));
            };
      }
      if (!Objects.equals(value, actual)) {
        return false;
      }
    }
    return true;
  }
}
