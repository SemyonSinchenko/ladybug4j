/** Ladybug4j storage: native storage reader: pages, columns, tables, indexes and snapshots. */
module io.github.semyonsinchenko.ladybug4j.storage {
  requires transitive io.github.semyonsinchenko.ladybug4j.catalog;
  requires transitive io.github.semyonsinchenko.ladybug4j.common;

  // Unstable SPI model: the scan, index and filter types storage providers exchange.
  exports io.github.semyonsinchenko.ladybug4j.storage.model;

  // The native provider's engine, for the modules that build and run it.
  exports io.github.semyonsinchenko.ladybug4j.storage to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.graph,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor,
      io.github.semyonsinchenko.ladybug4j.tools;

  // SPI: storage providers (plugins and the built-in native provider implement it).
  exports io.github.semyonsinchenko.ladybug4j.storage.spi;
  exports io.github.semyonsinchenko.ladybug4j.storage.transaction to
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor;
  exports io.github.semyonsinchenko.ladybug4j.storage.wal to
      io.github.semyonsinchenko.ladybug4j.tools;
}
