package io.github.semyonsinchenko.ladybug4j.server;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The server's settings under the {@code ladybug4j} prefix.
 *
 * @param database the served database
 * @param bolt the Bolt listener
 * @param auth how Bolt clients authenticate
 */
@ConfigurationProperties("ladybug4j")
public record ServerSettings(
    @DefaultValue DatabaseSettings database,
    @DefaultValue BoltSettings bolt,
    @DefaultValue AuthSettings auth) {

  /**
   * @param path the database directory
   * @param options database options by their public keys ({@code threads}, {@code
   *     memory_budget_bytes}, {@code max_running_queries}, ...), passed to {@code
   *     DatabaseOptions.with}
   */
  public record DatabaseSettings(String path, @DefaultValue Map<String, String> options) {}

  /**
   * @param host the address to listen on
   * @param port the TCP port; {@code 0} picks a free one
   * @param maxConnections the most open Bolt connections; a connection beyond it is closed at once
   * @param idleTimeout how long a connection may stay silent between messages before it is closed,
   *     with any result it holds
   * @param shutdownTimeout how long shutdown waits for cancelled sessions to end
   * @param sslBundle the name of a Spring Boot SSL bundle ({@code spring.ssl.bundle.*}) for TLS, or
   *     empty for plain TCP
   */
  public record BoltSettings(
      @DefaultValue("localhost") String host,
      @DefaultValue("7687") int port,
      @DefaultValue("100") int maxConnections,
      @DefaultValue("10m") Duration idleTimeout,
      @DefaultValue("30s") Duration shutdownTimeout,
      @DefaultValue("") String sslBundle) {}

  /**
   * @param mode {@code static} checks basic credentials against {@code users}; {@code none} accepts
   *     every client and is for local development only
   * @param users user names and their passwords, for the {@code static} mode
   */
  public record AuthSettings(
      @DefaultValue("static") Mode mode, @DefaultValue Map<String, String> users) {

    /** The authentication modes. */
    public enum Mode {
      STATIC,
      NONE
    }
  }
}
