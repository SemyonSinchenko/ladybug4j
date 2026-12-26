package io.github.semyonsinchenko.ladybug4j.server;

import io.github.semyonsinchenko.ladybug4j.api.Database;
import io.github.semyonsinchenko.ladybug4j.api.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.bolt.BoltAuthenticator;
import io.github.semyonsinchenko.ladybug4j.bolt.BoltResultFormat;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * The server application: opens the configured database with the Bolt result format and serves it
 * through {@link BoltServer}. Configuration comes from the standard Spring Boot sources ({@code
 * application.yaml}, environment variables, {@code --key=value} arguments) under the {@code
 * ladybug4j} prefix ({@link ServerSettings}).
 */
@SpringBootApplication
@EnableConfigurationProperties(ServerSettings.class)
public class LadybugServer {

  public static void main(String[] args) {
    SpringApplication.run(LadybugServer.class, args);
  }

  /**
   * The served database; Spring closes it after the Bolt listener stopped, because the listener
   * depends on it.
   */
  @Bean(destroyMethod = "close")
  Database database(ServerSettings settings) {
    ServerSettings.DatabaseSettings database = settings.database();
    if (database.path() == null || database.path().isBlank()) {
      throw new IllegalStateException(
          "No database to serve: set ladybug4j.database.path to a Ladybug database directory");
    }
    DatabaseOptions options = DatabaseOptions.defaults();
    for (Map.Entry<String, String> option : database.options().entrySet()) {
      options = options.with(option.getKey(), option.getValue());
    }
    return Database.open(
        Path.of(database.path()), options.withResultFormat(new BoltResultFormat()));
  }

  @Bean
  BoltAuthenticator boltAuthenticator(ServerSettings settings) {
    return StaticUsers.of(settings.auth());
  }
}
