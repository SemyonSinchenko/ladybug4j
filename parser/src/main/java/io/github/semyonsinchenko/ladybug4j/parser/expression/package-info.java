/**
 * Unbound parsed expressions, mirroring native {@code src/include/parser/expression}.
 *
 * <p>Every node is an immutable record carrying the native raw name and a {@link
 * io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan} on the original input. The only
 * shape divergence from native is that the projection alias lives on {@code
 * io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem} instead of on the expression.
 */
package io.github.semyonsinchenko.ladybug4j.parser.expression;
