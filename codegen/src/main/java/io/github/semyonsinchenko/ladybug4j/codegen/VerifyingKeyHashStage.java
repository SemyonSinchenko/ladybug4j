package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.KeyHashStage;
import java.util.List;

/**
 * A generated key hashing in verification mode or under the injected wrong result (change 136,
 * design D7): after the generated stage hashed a batch, the wrong-result fault perturbs the first
 * tuple's hash, and verification recomputes every tuple's hash through the interpreted per-row hash
 * and the combine definition, failing at the first difference with the operator's name.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), as the stage it wraps.
 */
final class VerifyingKeyHashStage implements KeyHashStage {

  private final KeyHashStage generated;
  private final KeyShape[] shapes;
  private final String operator;
  private final boolean verify;
  private final boolean fault;

  VerifyingKeyHashStage(
      KeyHashStage generated, List<KeyType> keys, String operator, boolean verify, boolean fault) {
    this.generated = generated;
    this.shapes = new KeyShape[keys.size()];
    for (int k = 0; k < shapes.length; k++) {
      shapes[k] = KeyShape.scalar(keys.get(k).physicalType());
    }
    this.operator = operator;
    this.verify = verify;
    this.fault = fault;
  }

  @Override
  public void hashKeys(
      VectorView[] keys, int[] keyFlat, int[] tuples, int count, VectorView hashes) {
    generated.hashKeys(keys, keyFlat, tuples, count, hashes);
    if (fault && count > 0) {
      hashes.setLong(tuples[0], hashes.getLong(tuples[0]) ^ 1);
    }
    if (!verify) {
      return;
    }
    for (int t = 0; t < count; t++) {
      long expected = 0;
      for (int k = 0; k < shapes.length; k++) {
        int row = keyFlat[k] >= 0 ? keyFlat[k] : tuples[t];
        long hash = VectorHashFunctions.hashAt(shapes[k], null, keys[k], row);
        expected = k == 0 ? hash : HashDefinitions.combine(expected, hash);
      }
      long actual = hashes.getLong(tuples[t]);
      if (actual != expected) {
        throw new CodegenVerificationException(
            operator
                + ": the generated key hash of tuple row "
                + tuples[t]
                + " is "
                + Long.toHexString(actual)
                + ", the interpreted hash "
                + Long.toHexString(expected));
      }
    }
  }

  @Override
  public void close() {
    generated.close();
  }
}
