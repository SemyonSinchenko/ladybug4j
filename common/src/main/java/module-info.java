/**
 * Ladybug4j common: shared vocabulary: types, vectors, memory, spill, support metadata and the
 * contract surface.
 */
module io.github.semyonsinchenko.ladybug4j.common {
  requires flatbuffers.java;
  requires java.management;

  exports io.github.semyonsinchenko.ladybug4j.common to
      io.github.semyonsinchenko.ladybug4j.main;
  // Unstable SPI model: internal IDs and the stable codes of enum constants.
  exports io.github.semyonsinchenko.ladybug4j.common.compat;
  exports io.github.semyonsinchenko.ladybug4j.common.compat.ser to
      io.github.semyonsinchenko.ladybug4j.catalog,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.function,
      io.github.semyonsinchenko.ladybug4j.graph,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor,
      io.github.semyonsinchenko.ladybug4j.storage,
      io.github.semyonsinchenko.ladybug4j.tools;
  // Unstable SPI model: the logical plan optimizer rules rewrite.
  exports io.github.semyonsinchenko.ladybug4j.common.contract;
  // Unstable SPI model: the governors, scopes and memory manager providers and formats use.
  exports io.github.semyonsinchenko.ladybug4j.common.memory;
  exports io.github.semyonsinchenko.ladybug4j.common.spill to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor;
  exports io.github.semyonsinchenko.ladybug4j.common.support to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.bolt,
      io.github.semyonsinchenko.ladybug4j.catalog,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.function,
      io.github.semyonsinchenko.ladybug4j.graph,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.optimizer,
      io.github.semyonsinchenko.ladybug4j.parser,
      io.github.semyonsinchenko.ladybug4j.planner,
      io.github.semyonsinchenko.ladybug4j.processor,
      io.github.semyonsinchenko.ladybug4j.s3,
      io.github.semyonsinchenko.ladybug4j.storage,
      io.github.semyonsinchenko.ladybug4j.tools,
      io.github.semyonsinchenko.ladybug4j.webhdfs;
  // Unstable SPI model: the logical plan optimizer rules rewrite.
  exports io.github.semyonsinchenko.ladybug4j.common.types;
  // Unstable SPI model: the column views result writers read.
  exports io.github.semyonsinchenko.ladybug4j.common.vector;
  exports io.github.semyonsinchenko.ladybug4j.common.vector.internal to
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.function,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor,
      io.github.semyonsinchenko.ladybug4j.storage;
  exports io.github.semyonsinchenko.ladybug4j.common.types.internal to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.bolt,
      io.github.semyonsinchenko.ladybug4j.catalog,
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.expression,
      io.github.semyonsinchenko.ladybug4j.function,
      io.github.semyonsinchenko.ladybug4j.graph,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor,
      io.github.semyonsinchenko.ladybug4j.storage;
  exports io.github.semyonsinchenko.ladybug4j.common.memory.accounting to
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.function,
      io.github.semyonsinchenko.ladybug4j.graph,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor,
      io.github.semyonsinchenko.ladybug4j.storage;
  exports io.github.semyonsinchenko.ladybug4j.common.compat.internal to
      io.github.semyonsinchenko.ladybug4j.catalog,
      io.github.semyonsinchenko.ladybug4j.function,
      io.github.semyonsinchenko.ladybug4j.parser,
      io.github.semyonsinchenko.ladybug4j.processor;
}
