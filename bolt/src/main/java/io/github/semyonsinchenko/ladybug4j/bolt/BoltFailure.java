package io.github.semyonsinchenko.ladybug4j.bolt;

/** A request the plugin refuses itself, with the Neo4j status code its {@code FAILURE} carries. */
final class BoltFailure extends RuntimeException {

  private final String code;

  BoltFailure(String code, String message) {
    super(message, null, false, false);
    this.code = code;
  }

  String code() {
    return code;
  }
}
