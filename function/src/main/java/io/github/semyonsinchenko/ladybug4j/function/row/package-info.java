/**
 * The row-format owner of every value form: the one place that knows the stored geometry, store,
 * load, copy and order-key encoding of fixed widths, Booleans, UTF-8 and internal IDs, and the one
 * place that maps a physical type to the key type and value form a key column uses.
 *
 * <p>These are storage operations, not value semantics. The per-value hash, equality and order-key
 * normalization are kernel definitions in {@code function.kernel}, so a generated stage can inline
 * them without a second implementation.
 */
package io.github.semyonsinchenko.ladybug4j.function.row;
