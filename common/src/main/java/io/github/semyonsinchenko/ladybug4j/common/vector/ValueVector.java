package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The column/buffer-view contract of the single runtime hierarchy.
 *
 * <p>Native counterpart: {@code src/include/common/vector/value_vector.h}. A value vector is a view
 * over Arrow-compatible data, validity, and offset buffers owned by an explicit owner; it borrows
 * storage and never allocates a field vector per expression or operator. Buffer implementations,
 * validity polarity, and kernel behavior arrive with the stage-05 memory model; this contract only
 * fixes the name, role, and lifetime boundary.
 *
 * <p>Lifetime: a vector view belongs to one {@link DataChunk} batch ({@code BATCH_LOCAL}).
 */
public interface ValueVector {}
