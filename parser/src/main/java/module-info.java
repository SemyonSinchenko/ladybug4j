/** Ladybug4j parser: cypher parser over the vendored ANTLR grammar. */
module io.github.semyonsinchenko.ladybug4j.parser {
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires org.antlr.antlr4.runtime;

  exports io.github.semyonsinchenko.ladybug4j.parser to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.main;
  exports io.github.semyonsinchenko.ladybug4j.parser.expression to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.planner;
  exports io.github.semyonsinchenko.ladybug4j.parser.query to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.planner;
}
