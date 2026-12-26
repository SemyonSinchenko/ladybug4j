/** Ladybug4j processor: physical operators and the pipeline runtime. */
module io.github.semyonsinchenko.ladybug4j.processor {
  requires io.github.semyonsinchenko.ladybug4j.binder;
  requires io.github.semyonsinchenko.ladybug4j.catalog;
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.expression;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.graph;
  requires io.github.semyonsinchenko.ladybug4j.planner;
  requires io.github.semyonsinchenko.ladybug4j.storage;
  requires java.management;
  requires static jdk.jfr;
  requires jdk.management;

  exports io.github.semyonsinchenko.ladybug4j.processor to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.main;
  exports io.github.semyonsinchenko.ladybug4j.processor.aggregate to
      io.github.semyonsinchenko.ladybug4j.codegen;
  exports io.github.semyonsinchenko.ladybug4j.processor.recursive to
      io.github.semyonsinchenko.ladybug4j.codegen;
  exports io.github.semyonsinchenko.ladybug4j.processor.result to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.main;
  exports io.github.semyonsinchenko.ladybug4j.processor.scan to
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.main;
  exports io.github.semyonsinchenko.ladybug4j.processor.sort to
      io.github.semyonsinchenko.ladybug4j.codegen;

  // SPI: result formats (plugins and the built-in Arrow format implement it).
  exports io.github.semyonsinchenko.ladybug4j.processor.spi;
}
