package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The one-batch contract of the single runtime hierarchy: a {@code DataChunk} is one batch over a
 * single row/factorization domain.
 *
 * <p>Native counterpart: {@code src/include/common/data_chunk/data_chunk.h}. A chunk groups value
 * vectors, a row count, the shared selection, and the factorization state of its domain; it is the
 * row and factorization domain that physical operators exchange. Buffer ownership and chunk
 * implementations arrive with the stage-05 memory model.
 *
 * <p>Lifetime: chunk state exists for one batch and closes its leases once ({@code BATCH_LOCAL}).
 */
public interface DataChunk {}
