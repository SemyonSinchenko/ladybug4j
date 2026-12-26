package io.github.semyonsinchenko.ladybug4j.server;

import io.github.semyonsinchenko.ladybug4j.api.Database;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Operations endpoints: a {@code ladybug4j} health contributor (up while the Bolt listener runs,
 * with the listener's and the database's admission counters as details) and gauges and counters for
 * the Bolt connections and query admission, under the {@code ladybug4j.} meter names.
 */
@Configuration(proxyBeanMethods = false)
class ServerOperations {

  @Bean
  HealthIndicator ladybug4jHealthIndicator(BoltServer bolt, Database database) {
    return () -> {
      Database.AdmissionStatus admission = database.admissionStatus();
      Health.Builder health = bolt.isRunning() ? Health.up() : Health.down();
      return health
          .withDetail("boltPort", bolt.port())
          .withDetail("boltConnections", bolt.openConnections())
          .withDetail("runningQueries", admission.running())
          .withDetail("queuedQueries", admission.queued())
          .withDetail("maxRunningQueries", admission.limit())
          .withDetail("rejectedQueries", admission.rejected())
          .build();
    };
  }

  @Bean
  MeterBinder ladybug4jMeters(BoltServer bolt, Database database) {
    return registry -> {
      Gauge.builder("ladybug4j.bolt.connections", bolt, BoltServer::openConnections)
          .description("Open Bolt connections")
          .register(registry);
      FunctionCounter.builder(
              "ladybug4j.bolt.connections.accepted", bolt, BoltServer::acceptedConnections)
          .description("Bolt connections accepted since start")
          .register(registry);
      FunctionCounter.builder(
              "ladybug4j.bolt.connections.refused", bolt, BoltServer::refusedConnections)
          .description("Bolt connections closed at once because the connection limit was reached")
          .register(registry);
      Gauge.builder("ladybug4j.queries.running", database, d -> d.admissionStatus().running())
          .description("Queries producing results now")
          .register(registry);
      Gauge.builder("ladybug4j.queries.queued", database, d -> d.admissionStatus().queued())
          .description("Queries waiting for a running slot")
          .register(registry);
      FunctionCounter.builder(
              "ladybug4j.queries.admitted", database, d -> d.admissionStatus().admitted())
          .description("Queries given a running slot since start")
          .register(registry);
      FunctionCounter.builder(
              "ladybug4j.queries.rejected", database, d -> d.admissionStatus().rejected())
          .description("Queries refused at once because the admission queue was full")
          .register(registry);
      FunctionCounter.builder(
              "ladybug4j.queries.timed.out", database, d -> d.admissionStatus().timedOut())
          .description("Queries that waited too long for a running slot")
          .register(registry);
    };
  }
}
