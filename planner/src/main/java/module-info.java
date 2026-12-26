/** Ladybug4j planner: logical planner. */
module io.github.semyonsinchenko.ladybug4j.planner {
  requires transitive io.github.semyonsinchenko.ladybug4j.binder;
  requires io.github.semyonsinchenko.ladybug4j.catalog;
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.parser;

  // Unstable SPI model: the logical plan that optimizer rules rewrite.
  exports io.github.semyonsinchenko.ladybug4j.planner.plan;
  exports io.github.semyonsinchenko.ladybug4j.planner to
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.optimizer,
      io.github.semyonsinchenko.ladybug4j.processor;
}
