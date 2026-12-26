/** The Arrow Java adapter: query results as Arrow Java readers over the engine's C stream. */
module io.github.semyonsinchenko.ladybug4j.arrow {
  requires transitive io.github.semyonsinchenko.ladybug4j.main;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires transitive org.apache.arrow.c;
  requires transitive org.apache.arrow.memory.core;
  requires transitive org.apache.arrow.vector;
  // Arrow finds its allocation manager by reflection; requiring the module resolves it.
  requires org.apache.arrow.memory.unsafe;

  exports io.github.semyonsinchenko.ladybug4j.arrow;
}
