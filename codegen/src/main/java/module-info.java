/**
 * Ladybug4j codegen: generated stages: the kernel emitter, fused stages and their class loading.
 */
module io.github.semyonsinchenko.ladybug4j.codegen {
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.expression;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.processor;
  requires static jdk.incubator.vector;
  requires static jdk.jfr;

  exports io.github.semyonsinchenko.ladybug4j.codegen to
      io.github.semyonsinchenko.ladybug4j.benchmark,
      io.github.semyonsinchenko.ladybug4j.main;
}
