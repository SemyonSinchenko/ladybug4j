package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStage;

/**
 * The generated key hashing of one key schema, standing for the interpreted hash paths of the hash
 * aggregate, the distinct sink and the hash-join build and probe. It computes exactly the hashes
 * those paths compute: the key hash definition of each key type, keys combined left to right by the
 * combine definition, a null key as the native null hash.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), as {@link OperatorStage}; its factory is
 * immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public interface KeyHashStage extends OperatorStage {

  /**
   * Writes, for each {@code t < count}, the combined hash of tuple {@code t}'s keys at row {@code
   * tuples[t]} of {@code hashes}. Key {@code k} is read at row {@code keyFlat[k]} when that is not
   * negative (a flat key, hashed once), otherwise at row {@code tuples[t]}. The tuples ascend, as
   * selections do, so the last is the largest.
   */
  void hashKeys(VectorView[] keys, int[] keyFlat, int[] tuples, int count, VectorView hashes);
}
