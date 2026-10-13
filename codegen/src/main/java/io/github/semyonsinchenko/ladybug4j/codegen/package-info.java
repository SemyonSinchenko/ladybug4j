/**
 * A deliberate JVM-specific execution backend with no native counterpart: generated code represents
 * only evaluator and virtual-call chains inside already-mapped physical pipelines.
 *
 * <p>Generated code is an execution backend, never a substitute for parsing, binding, logical
 * planning, optimization, physical mapping, CSR, indexes, or storage decoding. Those layers keep
 * their native-shaped contracts, and a compilation failure falls back only to a semantically
 * complete scalar implementation.
 */
package io.github.semyonsinchenko.ladybug4j.codegen;
