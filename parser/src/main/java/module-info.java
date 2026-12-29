/** Ladybug4j parser: cypher parser over the vendored ANTLR grammar. */
module io.github.semyonsinchenko.ladybug4j.parser {
  requires transitive io.github.semyonsinchenko.ladybug4j.common;
  requires org.antlr.antlr4.runtime;

  // Unstable SPI model: the kinds and source spans the bound statement shares with the parser.
  exports io.github.semyonsinchenko.ladybug4j.parser.model;
  exports io.github.semyonsinchenko.ladybug4j.parser to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.main;
  exports io.github.semyonsinchenko.ladybug4j.parser.expression to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.planner;
  exports io.github.semyonsinchenko.ladybug4j.parser.query to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.planner;
}
