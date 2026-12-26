/** Ladybug4j main: database, connections, results and the client session; the user API. */
module io.github.semyonsinchenko.ladybug4j.main {
  requires transitive io.github.semyonsinchenko.ladybug4j.binder;
  requires io.github.semyonsinchenko.ladybug4j.catalog;
  // Optional: without it the engine runs interpreted (CodegenSupport).
  requires static io.github.semyonsinchenko.ladybug4j.codegen;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.expression;
  requires transitive io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.graph;
  requires transitive io.github.semyonsinchenko.ladybug4j.optimizer;
  requires io.github.semyonsinchenko.ladybug4j.parser;
  requires io.github.semyonsinchenko.ladybug4j.planner;
  requires transitive io.github.semyonsinchenko.ladybug4j.processor;
  requires transitive io.github.semyonsinchenko.ladybug4j.storage;
  // Optional: the launcher's inspect and wal commands (OptionalModule.TOOLS).
  requires static io.github.semyonsinchenko.ladybug4j.tools;
  // Its support catalog joins the registry when the plugin is present.
  requires static io.github.semyonsinchenko.ladybug4j.s3;
  requires static io.github.semyonsinchenko.ladybug4j.webhdfs;
  requires java.logging;
  requires java.management;
  requires static jdk.jfr;
  requires jdk.management;

  exports io.github.semyonsinchenko.ladybug4j.api;
  // The Bolt plugin reads its support entries and the build version.
  exports io.github.semyonsinchenko.ladybug4j.main to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.bolt;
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
