/** Ladybug4j planner: logical planner. */
module io.github.semyonsinchenko.ladybug4j.planner {
  requires io.github.semyonsinchenko.ladybug4j.binder;
  requires io.github.semyonsinchenko.ladybug4j.catalog;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.parser;

  // Unstable SPI model: the logical plan optimizer rules rewrite.
  exports io.github.semyonsinchenko.ladybug4j.planner;
}
