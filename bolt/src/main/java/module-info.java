/**
 * The Bolt protocol plugin: a PackStream result format and a transport-free Bolt 5.0-5.4 server.
 */
module io.github.semyonsinchenko.ladybug4j.bolt {
  requires transitive io.github.semyonsinchenko.ladybug4j.main;
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires transitive io.github.semyonsinchenko.ladybug4j.processor;

  exports io.github.semyonsinchenko.ladybug4j.bolt;

  provides io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat with
      io.github.semyonsinchenko.ladybug4j.bolt.BoltResultFormat;
}
