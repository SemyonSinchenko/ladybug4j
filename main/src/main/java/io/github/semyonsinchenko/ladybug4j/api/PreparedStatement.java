package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.main.client.ClientErrors;

/**
 * A query prepared by {@link Connection#prepare}; run it with {@link Connection#execute}, as often
 * as needed. Safe to share between threads.
 */
public final class PreparedStatement {

  final io.github.semyonsinchenko.ladybug4j.main.PreparedStatement engine;

  PreparedStatement(io.github.semyonsinchenko.ladybug4j.main.PreparedStatement engine) {
    this.engine = engine;
  }

  /** The query text. */
  public String query() {
    return engine.query();
  }

  /**
   * The plan the query runs, as text.
   *
   * @throws ClientException {@link ClientErrorCodes#BINDER} when a parameter has no value yet
   */
  public String explain() {
    try {
      return engine.explain();
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }
}
