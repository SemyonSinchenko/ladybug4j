/**
 * The Ladybug {@code v0.22.1}-derived Cypher parser: {@link
 * io.github.semyonsinchenko.ladybug4j.parser.Parser#parseQuery(String)}, its diagnostics, and the
 * statement root.
 *
 * <p>Native counterpart: {@code src/parser} and {@code src/include/parser}. The copied grammar and
 * its provenance live in this subproject's {@code src/antlr4} and {@code provenance} directories;
 * generated ANTLR classes are build artifacts in the {@code .antlr} subpackage, used only by
 * package-private classes and never part of a public signature. The AST lives in {@code .query} and
 * {@code .expression}; it is immutable, carries native raw names, and stores the projection alias
 * on {@code ProjectionItem} rather than on the expression (the one shape divergence from native).
 * Accepted syntax outside the benchmark subset fails with {@link
 * io.github.semyonsinchenko.ladybug4j.parser.UnsupportedSyntaxException}.
 */
package io.github.semyonsinchenko.ladybug4j.parser;
