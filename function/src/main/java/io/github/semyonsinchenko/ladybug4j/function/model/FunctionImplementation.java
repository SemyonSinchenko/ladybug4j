package io.github.semyonsinchenko.ladybug4j.function.model;

/**
 * What evaluates an overload: a built-in {@link ScalarImplementation}, whose kernels are generated
 * at build time, or a plugin's {@link io.github.semyonsinchenko.ladybug4j.function.spi
 * .ScalarDefinition}. Not sealed: tests load the modules from the class path, where a sealed type's
 * subtypes must share its package.
 */
public interface FunctionImplementation {}
