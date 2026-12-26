package io.github.semyonsinchenko.ladybug4j.server;

import io.github.semyonsinchenko.ladybug4j.bolt.BoltAuthenticator;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * Basic authentication against a fixed user table from the settings, compared in constant time; or,
 * in the {@code none} mode, no authentication at all. Directory and token back-ends are draft 354.
 */
final class StaticUsers implements BoltAuthenticator {

  private final Map<String, byte[]> passwords;

  private StaticUsers(Map<String, byte[]> passwords) {
    this.passwords = passwords;
  }

  static BoltAuthenticator of(ServerSettings.AuthSettings auth) {
    return switch (auth.mode()) {
      case NONE -> token -> true;
      case STATIC -> {
        if (auth.users().isEmpty()) {
          throw new IllegalStateException(
              "No Bolt users: add ladybug4j.auth.users.<name>=<password>, or set"
                  + " ladybug4j.auth.mode=none for local development");
        }
        Map<String, byte[]> table = new java.util.HashMap<>();
        auth.users()
            .forEach(
                (name, password) -> table.put(name, password.getBytes(StandardCharsets.UTF_8)));
        yield new StaticUsers(Map.copyOf(table));
      }
    };
  }

  @Override
  public boolean authenticate(Map<String, Object> token) {
    if (!"basic".equals(token.get("scheme"))
        || !(token.get("principal") instanceof String principal)
        || !(token.get("credentials") instanceof String credentials)) {
      return false;
    }
    byte[] expected = passwords.get(principal);
    byte[] given = credentials.getBytes(StandardCharsets.UTF_8);
    // Compare against a dummy for unknown users too, so timing does not reveal user names.
    boolean matches =
        MessageDigest.isEqual(expected == null ? new byte[given.length] : expected, given);
    return expected != null && matches;
  }
}
