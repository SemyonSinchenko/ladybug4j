/** Ladybug4j expression: expression evaluation and the interpreter kernels. */
module io.github.semyonsinchenko.ladybug4j.expression {
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.function;

  exports io.github.semyonsinchenko.ladybug4j.expression to
      io.github.semyonsinchenko.ladybug4j.codegen,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor;
}
