package io.github.semyonsinchenko.ladybug4j.binder.bound;

/**
 * The parsed body of an unbound lambda, opaque outside the binder: only the binder reads it, when
 * the list lambda function binds the body once the list's element type is known. A bound lambda no
 * longer holds it, so no plan does.
 */
public interface UnboundLambdaBody {}
