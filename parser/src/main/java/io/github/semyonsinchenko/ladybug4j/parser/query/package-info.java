/**
 * Query AST mirroring native {@code src/include/parser/query}: regular and single queries, reading
 * clauses, graph patterns, and the return projection.
 *
 * <p>All nodes are immutable records with unmodifiable child lists and are safe to share between
 * threads. Every clause, pattern, and projection node carries a {@link
 * io.github.semyonsinchenko.ladybug4j.parser.SourceSpan} on the original input. Fields that native
 * models but this stage never fills (union parts, query parts, path names, optional match,
 * recursive rel types) keep their native shape; the transformer rejects the syntax that would fill
 * them.
 */
package io.github.semyonsinchenko.ladybug4j.parser.query;
