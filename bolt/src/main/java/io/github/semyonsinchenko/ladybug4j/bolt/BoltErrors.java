package io.github.semyonsinchenko.ladybug4j.bolt;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;

/**
 * Neo4j status codes for engine failures, from the client error's cause class first and its code
 * second. The codes are those of the Neo4j status-code reference (neo4j.com/docs/status-codes, "All
 * errors", read 2026-12-26): client errors for what the query or its values did wrong, transient
 * errors for what a retry may fix, database errors for the rest.
 */
final class BoltErrors {

  static final String SYNTAX = "Neo.ClientError.Statement.SyntaxError";
  static final String SEMANTIC = "Neo.ClientError.Statement.SemanticError";
  static final String ARITHMETIC = "Neo.ClientError.Statement.ArithmeticError";
  static final String ARGUMENT = "Neo.ClientError.Statement.ArgumentError";
  static final String UNSUPPORTED = "Neo.ClientError.Statement.UnsupportedOperationError";
  static final String TERMINATED = "Neo.ClientError.Transaction.Terminated";
  static final String TIMED_OUT = "Neo.ClientError.Transaction.TransactionTimedOut";
  static final String MEMORY = "Neo.TransientError.General.TransactionMemoryLimit";
  static final String BUSY = "Neo.TransientError.Statement.ExecutionTimeout";
  static final String QUEUE_FULL = "Neo.TransientError.Request.NoThreadsAvailable";
  static final String EXECUTION_FAILED = "Neo.DatabaseError.Statement.ExecutionFailed";
  static final String UNKNOWN = "Neo.DatabaseError.General.UnknownError";
  static final String UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized";
  static final String INVALID_REQUEST = "Neo.ClientError.Request.Invalid";

  private BoltErrors() {}

  /** The status code of {@code failure}. */
  static String code(ClientException failure) {
    String cause = failure.causeCode();
    if (cause.equals(ClientErrorCodes.UNSUPPORTED)) {
      return UNSUPPORTED;
    }
    if (cause.equals(ClientErrorCodes.VALUE_OVERFLOW)
        || cause.equals(ClientErrorCodes.VALUE_RUNTIME)) {
      return ARITHMETIC;
    }
    if (cause.equals(ClientErrorCodes.VALUE_CONVERSION)) {
      return ARGUMENT;
    }
    return switch (failure.code()) {
      case ClientErrorCodes.PARSER -> SYNTAX;
      case ClientErrorCodes.BINDER -> SEMANTIC;
      case ClientErrorCodes.INVALID_ARGUMENT -> ARGUMENT;
      case "LBJ-processor-execution-cancelled" -> TERMINATED;
      case "LBJ-processor-execution-timeout" -> TIMED_OUT;
      case "LBJ-processor-memory-limit" -> MEMORY;
      case "LBJ-processor-admission-timeout" -> BUSY;
      case "LBJ-processor-admission-rejected" -> QUEUE_FULL;
      case "LBJ-processor-execution-failed" -> EXECUTION_FAILED;
      default -> UNKNOWN;
    };
  }
}
