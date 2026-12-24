package io.github.semyonsinchenko.ladybug4j.function.kernel;

import java.util.List;
import java.util.Objects;

/**
 * One extracted definition: the owner class's simple name, the method name, its parameter types and
 * names as written, its return type, the verbatim source text of its statements, the verbatim
 * source text of its final {@code return} expression, whether it takes an {@link ErrorSink}, and
 * whether it is throw-free: free of division and remainder, and calling only JDK methods that
 * return a value for every argument and its error sink's {@code fail()}, so it throws on no input
 * bit pattern (it may record a failure). It is total when it is throw-free and not fallible: it
 * neither throws nor fails on any input bit pattern.
 *
 * <p>Instances are generated at build time from the {@code *Definitions} sources into {@code
 * KernelBodies}; a body's text is exactly the source slice, so the emitter can inline it without
 * re-typing it.
 *
 * <p>Lifetime: immutable build-time metadata ({@code IMMUTABLE_PLAN}).
 */
public record KernelBody(
    String owner,
    String method,
    List<String> parameterTypes,
    List<String> parameterNames,
    String returnType,
    String statements,
    String resultExpression,
    boolean fallible,
    boolean total,
    boolean throwFree) {

  public KernelBody {
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(method, "method");
    parameterTypes = List.copyOf(parameterTypes);
    parameterNames = List.copyOf(parameterNames);
    Objects.requireNonNull(returnType, "returnType");
    Objects.requireNonNull(statements, "statements");
    Objects.requireNonNull(resultExpression, "resultExpression");
    if (fallible && total) {
      throw new IllegalArgumentException(owner + "." + method + ": a fallible body is not total");
    }
    if (total && !throwFree) {
      throw new IllegalArgumentException(owner + "." + method + ": a total body is throw-free");
    }
    if (parameterTypes.size() != parameterNames.size()) {
      throw new IllegalArgumentException(
          owner + "." + method + ": parameter types and names differ in length");
    }
  }
}
