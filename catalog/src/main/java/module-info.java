/** Ladybug4j catalog: catalog model and its native decoder. */
module io.github.semyonsinchenko.ladybug4j.catalog {
  requires transitive io.github.semyonsinchenko.ladybug4j.common;

  // Unstable SPI model: the logical plan optimizer rules rewrite.
  exports io.github.semyonsinchenko.ladybug4j.catalog;
  exports io.github.semyonsinchenko.ladybug4j.catalog.internal to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.storage;
}
