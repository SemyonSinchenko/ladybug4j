package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The ordered-selection contract of the single runtime hierarchy.
 *
 * <p>Native counterpart: {@code src/include/common/data_chunk/sel_vector.h}. Selections preserve
 * {@code ALL}, ordered {@code INDEXED}, and {@code BITMASK} forms with ordered, unique positions;
 * hidden compaction is forbidden. Selection behavior arrives with the stage-05 memory model.
 *
 * <p>Lifetime: a selection belongs to one {@link DataChunk} batch ({@code BATCH_LOCAL}).
 */
public interface SelectionVector {}
