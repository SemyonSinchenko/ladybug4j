/**
 * The binder: {@link io.github.semyonsinchenko.ladybug4j.binder.Binder} turns a parsed {@code
 * QUERY} statement into an immutable bound statement (query graphs, typed expressions with native
 * unique names, projection, and result schema) against a catalog snapshot and the function
 * registry, plus the stable placeholders for natively valid constructs not yet supported. The
 * binding rules are specified in {@code openspec/specs/binder/query-binding/spec.md}.
 *
 * <p>Native counterpart: {@code src/binder} and {@code src/include/binder} of Ladybug {@code
 * v0.21.1}, including the {@code BoundStatementRewriter} steps native runs inside binding.
 */
package io.github.semyonsinchenko.ladybug4j.binder;
