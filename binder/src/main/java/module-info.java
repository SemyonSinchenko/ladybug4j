/** Ladybug4j binder: binder: semantic analysis of parsed statements. */
module io.github.semyonsinchenko.ladybug4j.binder {
  requires transitive io.github.semyonsinchenko.ladybug4j.catalog;
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires transitive io.github.semyonsinchenko.ladybug4j.function;
  requires transitive io.github.semyonsinchenko.ladybug4j.parser;

  // Unstable SPI model: the bound statement and expressions plans refer to.
  exports io.github.semyonsinchenko.ladybug4j.binder.bound;

  // SPI: table functions (plugins and the built-in table functions implement it).
  exports io.github.semyonsinchenko.ladybug4j.binder.spi;
  exports io.github.semyonsinchenko.ladybug4j.binder to
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor;
}
