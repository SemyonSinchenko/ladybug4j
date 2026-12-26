package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.main.client.ClientErrors;

/**
 * A session on a {@link Database}: it prepares and runs one query at a time. Use one connection per
 * thread; {@link #interrupt()} and {@link #close()} may come from any thread.
 *
 * <p>Every method throws only {@link ClientException}.
 */
public final class Connection implements AutoCloseable {

  private final io.github.semyonsinchenko.ladybug4j.main.Database database;
  private final io.github.semyonsinchenko.ladybug4j.main.Connection engine;

  Connection(
      io.github.semyonsinchenko.ladybug4j.main.Database database,
      io.github.semyonsinchenko.ladybug4j.main.Connection engine) {
    this.database = database;
    this.engine = engine;
  }

  /** The session time zone, {@code UTC} unless {@link #setTimeZone} changed it. */
  public String timeZone() {
    return engine.timeZone();
  }

  /**
   * Sets the time zone later queries use, such as {@code Europe/Berlin} or {@code +02:00}.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for an unknown zone, leaving
   *     the zone unchanged
   */
  public void setTimeZone(String zone) {
    try {
      engine.setTimeZone(zone);
    } catch (IllegalArgumentException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /** The name of the result format later queries return, {@code arrow} unless changed. */
  public String resultFormat() {
    return engine.resultFormat();
  }

  /**
   * Selects the result format later queries return: {@code arrow}, or a format added through {@link
   * DatabaseOptions#withResultFormat}.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for an unknown format,
   *     leaving the format unchanged
   */
  public void setResultFormat(String name) {
    try {
      engine.setResultFormat(name);
    } catch (IllegalArgumentException invalid) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, invalid.getMessage());
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /** Prepares {@code query} without parameter values. */
  public PreparedStatement prepare(String query) {
    return prepare(query, QueryParameters.empty());
  }

  /**
   * Prepares {@code query}, a single read-only statement; {@code values} become its default
   * parameter values.
   *
   * @throws ClientException {@link ClientErrorCodes#PARSER} or {@link ClientErrorCodes#BINDER} with
   *     the position of the offending text, or the code of an unsupported feature
   */
  public PreparedStatement prepare(String query, QueryParameters values) {
    requireArguments(query, values);
    try {
      return new PreparedStatement(engine.prepare(query, values.engine));
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /** Prepares and runs {@code query} without parameter values. */
  public QueryResult query(String query) {
    return query(query, QueryParameters.empty());
  }

  /** Prepares and runs {@code query} with {@code values}. */
  public QueryResult query(String query, QueryParameters values) {
    return execute(prepare(query, values), QueryParameters.empty());
  }

  /** Runs {@code statement} with its default parameter values. */
  public QueryResult execute(PreparedStatement statement) {
    return execute(statement, QueryParameters.empty());
  }

  /**
   * Runs {@code statement}; {@code values} override its defaults for this run only. The result
   * streams while the query runs.
   */
  public QueryResult execute(PreparedStatement statement, QueryParameters values) {
    requireArguments(statement, values);
    try {
      return new QueryResult(database, engine.execute(statement.engine, values.engine));
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * Starts {@code statement} as {@link #execute(PreparedStatement, QueryParameters)} does, but
   * returns as soon as it runs, without waiting for its first rows: a failure while it runs comes
   * from {@link QueryResult#nextUnit()} instead. Useful to answer a client before slow rows exist.
   */
  public QueryResult start(PreparedStatement statement, QueryParameters values) {
    requireArguments(statement, values);
    try {
      return new QueryResult(database, engine.start(statement.engine, values.engine));
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /** Cancels the running query, if any, without waiting. */
  public void interrupt() {
    engine.interrupt();
  }

  /** Closes the connection and cancels its running query. Idempotent. */
  @Override
  public void close() {
    engine.close();
  }

  private static void requireArguments(Object first, QueryParameters values) {
    if (first == null || values == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "argument is null");
    }
  }
}
