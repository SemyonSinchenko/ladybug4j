package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Groups DataChunks, multiplicities, and factorization domains for one operator pipeline.
 *
 * <p>Native counterpart: {@code src/include/processor/result/result_set.h}. The result set borrows
 * the {@code common.vector} runtime-hierarchy views ({@link
 * io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk} and friends) and never introduces a
 * second owning batch or column hierarchy.
 *
 * <p>Lifetime: the result-set shell lives for one task/worker ({@code WORKER_LOCAL}), while its
 * current chunk views live for one batch ({@code BATCH_LOCAL}).
 */
public interface ResultSet {}
