/**
 * Function contracts: the built-in {@link
 * io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry} of the benchmark subset with
 * native overload matching and cast rules, function descriptors and overloads carrying null,
 * determinism, side-effect, error, implementation, vector, and ABI metadata, and the
 * table-function, unsupported-builtin, extension, and arbitrary-UDF placeholders. Per-value
 * semantics live in {@code function.scalar}; byte-string kernels in {@code function.string}.
 *
 * <p>Native counterpart: {@code src/function} and {@code src/include/function} of Ladybug {@code
 * v0.22.1}. Native extension loading maps partly here and partly to the {@code catalog} module
 * placeholders.
 */
package io.github.semyonsinchenko.ladybug4j.function;
