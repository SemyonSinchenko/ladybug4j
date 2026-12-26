/** Ladybug4j optimizer: optimizer rules and cost model. */
module io.github.semyonsinchenko.ladybug4j.optimizer {
  requires transitive io.github.semyonsinchenko.ladybug4j.binder;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires transitive io.github.semyonsinchenko.ladybug4j.planner;

  // Unstable SPI model: statistics and the cardinality estimator rules read.
  exports io.github.semyonsinchenko.ladybug4j.optimizer.estimate;

  // SPI: optimizer rules (plugins and every built-in pass implement it).
  exports io.github.semyonsinchenko.ladybug4j.optimizer.spi;
  exports io.github.semyonsinchenko.ladybug4j.optimizer to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.main;
}
