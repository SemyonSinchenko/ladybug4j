package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.parser.ConversionException;
import io.github.semyonsinchenko.ladybug4j.parser.ParserException;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts.PendingArtifactException;

/** Maps every failure of a session method to the one {@link ClientException} that may cross. */
public final class ClientErrors {

  private static final System.Logger LOGGER = System.getLogger(ClientErrors.class.getName());

  private ClientErrors() {}

  /**
   * The client error for {@code failure}. Parser and binder failures keep their native text and
   * span; unsupported features and execution failures keep their stable diagnostic as the code;
   * anything else is internal, with the original type and message in the message, and is logged at
   * error level with its stack trace, which the client error never carries.
   *
   * @throws VirtualMachineError unchanged, when {@code failure} is one
   */
  public static ClientException map(Throwable failure) {
    return switch (failure) {
      case VirtualMachineError error -> throw error;
      case ClientException client -> client;
      case ParserException parser -> positioned(ClientErrorCodes.PARSER, parser, parser.span());
      // A literal the transformer cannot convert is a parser-stage failure with native text.
      case ConversionException conversion ->
          positioned(ClientErrorCodes.PARSER, conversion, conversion.span());
      case BinderException binder -> positioned(ClientErrorCodes.BINDER, binder, binder.span());
      case UnsupportedFeatureException unsupported ->
          new ClientException(
              unsupported.diagnosticId(), ClientErrorCodes.UNSUPPORTED, unsupported.getMessage());
      case QueryExecutionException execution ->
          new ClientException(
              execution.diagnosticId(), causeCode(execution), execution.getMessage());
      // A changed database refused at snapshot acquisition, open, or statistics collection.
      case DatabaseChangedException changed ->
          new ClientException(changed.diagnosticId(), changed.getMessage());
      default -> internal(failure);
    };
  }

  /**
   * The client error for a failure to open a database: a pending artifact or an unsupported or
   * malformed file is {@link ClientErrorCodes#OPEN}; anything else maps as {@link #map}.
   */
  public static ClientException mapOpen(Throwable failure) {
    return switch (failure) {
      case PendingArtifactException pending ->
          new ClientException(ClientErrorCodes.OPEN, pending.getMessage());
      case FormatException format ->
          new ClientException(ClientErrorCodes.OPEN, messageWithCause(format));
      default -> map(failure);
    };
  }

  /**
   * The class of what caused {@code execution}: the first unsupported feature or native value error
   * in its cause chain, else its own diagnostic.
   */
  private static String causeCode(QueryExecutionException execution) {
    if (execution.diagnosticId().equals(QueryExecutionException.AGGREGATE_OVERFLOW)) {
      return ClientErrorCodes.VALUE_OVERFLOW;
    }
    for (Throwable cause = execution.getCause(); cause != null; cause = cause.getCause()) {
      switch (cause) {
        case UnsupportedFeatureException unsupported -> {
          return ClientErrorCodes.UNSUPPORTED;
        }
        case FunctionValueException value -> {
          return switch (value.kind()) {
            case CONVERSION -> ClientErrorCodes.VALUE_CONVERSION;
            case OVERFLOW -> ClientErrorCodes.VALUE_OVERFLOW;
            case RUNTIME -> ClientErrorCodes.VALUE_RUNTIME;
          };
        }
        default -> {}
      }
    }
    return execution.diagnosticId();
  }

  private static ClientException positioned(String code, Throwable failure, SourceSpan span) {
    if (span == null) {
      return new ClientException(code, failure.getMessage());
    }
    return new ClientException(code, failure.getMessage(), span.startOffset(), span.endOffset());
  }

  private static ClientException internal(Throwable failure) {
    String message = messageWithCause(failure);
    LOGGER.log(System.Logger.Level.ERROR, ClientErrorCodes.INTERNAL + ": " + message, failure);
    return new ClientException(ClientErrorCodes.INTERNAL, message);
  }

  /** The type and message of {@code failure}, followed by those of its cause, if any. */
  private static String messageWithCause(Throwable failure) {
    String message = failure.getClass().getName() + ": " + failure.getMessage();
    Throwable cause = failure.getCause();
    return cause == null
        ? message
        : message + " (caused by " + cause.getClass().getName() + ": " + cause.getMessage() + ")";
  }
}
