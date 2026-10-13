package io.github.semyonsinchenko.ladybug4j.function;

/**
 * Function descriptor root.
 *
 * <p>Native counterpart: {@code src/include/function/function.h}. Name-level contract only;
 * binding-time function resolution arrives with later stages.
 *
 * <p>Lifetime: a function descriptor is immutable catalog/plan metadata ({@code IMMUTABLE_PLAN}).
 */
public interface FunctionDescriptor {}
