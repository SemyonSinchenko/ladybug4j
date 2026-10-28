/**
 * The logical planner: native-shaped logical operators with factorization schemas, the
 * deterministic statistics-free reference plan of a bound read-only statement, physical
 * alternatives recorded as candidates, and the join-order enumeration the optimizer chooses from.
 *
 * <p>Native counterpart: {@code src/planner} and {@code src/include/planner} of Ladybug {@code
 * v0.21.1}. Cost-based join ordering and physical access selection are optimizer scope. The
 * planning rules are specified in {@code openspec/specs/planner/logical-query/spec.md}.
 */
package io.github.semyonsinchenko.ladybug4j.planner;
