package io.github.semyonsinchenko.ladybug4j.main.client;

/**
 * The stable {@link ClientException#code()} values that the client session defines itself.
 * Unsupported features and execution failures use their existing stable diagnostic identifiers
 * instead.
 */
public final class ClientErrorCodes {

  /** A syntax error; the message is the native parser text. */
  public static final String PARSER = "LBJ-client-parser";

  /** A binding error; the message is the native binder text. */
  public static final String BINDER = "LBJ-client-binder";

  /** The database could not be opened: a pending WAL or shadow artifact, or an unsupported file. */
  public static final String OPEN = "LBJ-client-open";

  /** Zero, a negative value, or a handle that was never issued. */
  public static final String INVALID_HANDLE = "LBJ-client-invalid-handle";

  /** A handle issued by another session. */
  public static final String FOREIGN_HANDLE = "LBJ-client-foreign-handle";

  /** A handle of this session that was already closed. */
  public static final String STALE_HANDLE = "LBJ-client-stale-handle";

  /** A call on a closed session. */
  public static final String SESSION_CLOSED = "LBJ-client-session-closed";

  /** A call the handle's state does not allow, such as a second run. */
  public static final String INVALID_STATE = "LBJ-client-invalid-state";

  /** An argument outside its domain, such as a cursor beyond the text. */
  public static final String INVALID_ARGUMENT = "LBJ-client-invalid-argument";

  /** A bounded wait, such as for a cancelled run to stop, ran out. */
  public static final String TIMEOUT = "LBJ-client-timeout";

  /**
   * The engine's startup validation failed in an embedding JVM: a missing required JVM option, an
   * unsupported Java version, or an unsupported platform; the message names every missing
   * requirement.
   */
  public static final String STARTUP = "LBJ-client-startup";

  /**
   * A result value has no Arrow form, such as a map with a null key; the message is native's
   * conversion text and the batch is not handed out.
   */
  public static final String ARROW_CONVERSION = "LBJ-client-arrow-conversion";

  /** An unexpected failure; the message names the original exception type. */
  public static final String INTERNAL = "LBJ-client-internal";

  private ClientErrorCodes() {}
}
