package io.github.semyonsinchenko.ladybug4j.bolt;

import java.util.Map;

/**
 * Checks a client's Bolt authentication token: the {@code HELLO} extra of Bolt 5.0 or the {@code
 * LOGON} token of 5.1 and later, with keys such as {@code scheme}, {@code principal} and {@code
 * credentials}. The host plugs in its back-end (a password file, LDAP, OIDC); the plugin keeps no
 * user store.
 *
 * <p>Threading: called on the connection's thread; may block on the back-end.
 */
@FunctionalInterface
public interface BoltAuthenticator {

  /** Whether {@code token} identifies an allowed user. The token's values are client input. */
  boolean authenticate(Map<String, Object> token);
}
