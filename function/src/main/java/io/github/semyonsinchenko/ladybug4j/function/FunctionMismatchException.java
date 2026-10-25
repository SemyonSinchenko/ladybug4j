package io.github.semyonsinchenko.ladybug4j.function;

/**
 * No overload of a function accepts the argument types. The message is the exact native text of
 * {@code BuiltInFunctionsUtils::getFunctionMatchFailureMsg} without the {@code Binder exception: }
 * prefix the binder adds when it reports the failure.
 */
public final class FunctionMismatchException extends RuntimeException {

  public FunctionMismatchException(String message) {
    super(message);
  }
}
