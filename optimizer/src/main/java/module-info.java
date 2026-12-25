/** Ladybug4j optimizer: optimizer rules and cost model. */
module io.github.semyonsinchenko.ladybug4j.optimizer {
  requires io.github.semyonsinchenko.ladybug4j.binder;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.planner;

  // Unstable SPI model: statistics and the cardinality estimator rules read.
  exports io.github.semyonsinchenko.ladybug4j.optimizer;

  // SPI: optimizer rules (plugins and every built-in pass implement it).
  exports io.github.semyonsinchenko.ladybug4j.optimizer.spi;
}
