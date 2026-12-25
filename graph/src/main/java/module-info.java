/** Ladybug4j graph: the recursive-traversal runtime: frontiers, level jobs and path searches. */
module io.github.semyonsinchenko.ladybug4j.graph {
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.storage;

  exports io.github.semyonsinchenko.ladybug4j.graph to
      io.github.semyonsinchenko.ladybug4j.binder,
      io.github.semyonsinchenko.ladybug4j.main,
      io.github.semyonsinchenko.ladybug4j.processor;
}
