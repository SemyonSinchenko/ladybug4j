/** Ladybug4j benchmark: benchmark harness; a build/support module no runtime module requires. */
module io.github.semyonsinchenko.ladybug4j.benchmark {
  requires io.github.semyonsinchenko.ladybug4j.codegen;
  requires io.github.semyonsinchenko.ladybug4j.common;
  requires io.github.semyonsinchenko.ladybug4j.function;
  requires io.github.semyonsinchenko.ladybug4j.main;
  requires io.github.semyonsinchenko.ladybug4j.optimizer;
  requires io.github.semyonsinchenko.ladybug4j.processor;
  requires io.github.semyonsinchenko.ladybug4j.storage;
  requires java.management;
  requires jdk.jfr;
  requires jdk.management;
  requires org.apache.arrow.c;
  requires org.apache.arrow.memory.core;
  requires org.apache.arrow.vector;
}
