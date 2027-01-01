/** Ladybug4j function: scalar, aggregate and table function definitions and kernels. */
module io.github.semyonsinchenko.ladybug4j.function {
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires static org.safere;
  requires static jdk.incubator.vector;

  exports io.github.semyonsinchenko.ladybug4j.function to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.optimizer,
      io.github.semyonsinchenko.ladybug4j.planner,
      io.github.semyonsinchenko.ladybug4j.processor;

  // Unstable SPI model: the descriptors and overloads a function library supplies.
  exports io.github.semyonsinchenko.ladybug4j.function.model;
  exports io.github.semyonsinchenko.ladybug4j.function.spi;
  exports io.github.semyonsinchenko.ladybug4j.function.aggregate to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.optimizer,
      io.github.semyonsinchenko.ladybug4j.processor;
  exports io.github.semyonsinchenko.ladybug4j.function.hash to
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.processor;
  exports io.github.semyonsinchenko.ladybug4j.function.kernel to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.processor;
  exports io.github.semyonsinchenko.ladybug4j.function.row to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.processor;
  exports io.github.semyonsinchenko.ladybug4j.function.scalar to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor;
  exports io.github.semyonsinchenko.ladybug4j.function.string to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor;
}
