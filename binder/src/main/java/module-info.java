/** Ladybug4j binder: binder: semantic analysis of parsed statements. */
module io.github.semyonsinchenko.ladybug4j.binder {
  requires io.github.semyonsinchenko.ladybug4j.catalog;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.parser;

  // Unstable SPI model: the logical plan optimizer rules rewrite.
  exports io.github.semyonsinchenko.ladybug4j.binder;
  exports io.github.semyonsinchenko.ladybug4j.binder.spi;
}
