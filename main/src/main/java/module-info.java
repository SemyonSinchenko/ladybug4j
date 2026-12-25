/** Ladybug4j main: database, connections, results and the client session; the user API. */
module io.github.semyonsinchenko.ladybug4j.main {
  requires io.github.semyonsinchenko.ladybug4j.binder;
  requires io.github.semyonsinchenko.ladybug4j.catalog;
  // Optional: without it the engine runs interpreted (CodegenSupport).
  requires static io.github.semyonsinchenko.ladybug4j.codegen;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.expression;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.graph;
  requires io.github.semyonsinchenko.ladybug4j.optimizer;
  requires io.github.semyonsinchenko.ladybug4j.parser;
  requires io.github.semyonsinchenko.ladybug4j.planner;
  requires io.github.semyonsinchenko.ladybug4j.processor;
  requires io.github.semyonsinchenko.ladybug4j.storage;
  // Optional: the launcher's inspect and wal commands (OptionalModule.TOOLS).
  requires static io.github.semyonsinchenko.ladybug4j.tools;
  requires java.logging;
  requires java.management;
  requires jdk.jfr;
  requires jdk.management;
  requires transitive org.apache.arrow.c;
  requires transitive org.apache.arrow.memory.core;
  requires transitive org.apache.arrow.vector;

  exports io.github.semyonsinchenko.ladybug4j.api;
  exports io.github.semyonsinchenko.ladybug4j.main to
      io.github.semyonsinchenko.ladybug4j.benchmark;
  exports io.github.semyonsinchenko.ladybug4j.main.client to
      io.github.semyonsinchenko.ladybug4j.benchmark;

  // Plugins found when the discover_plugins option is on (off by default).
  uses io.github.semyonsinchenko.ladybug4j.function.spi.FunctionLibrary;
  uses io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
  uses io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
  uses io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
  uses io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
  uses io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;
}
