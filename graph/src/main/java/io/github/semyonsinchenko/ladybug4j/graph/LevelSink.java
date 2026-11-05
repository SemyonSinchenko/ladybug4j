package io.github.semyonsinchenko.ladybug4j.graph;

/**
 * Borrows one complete level on the coordinator. False stops normally; the view expires when this
 * call returns.
 *
 * <p>Lifetime: immutable callback contract ({@code IMMUTABLE_PLAN}); borrowed state belongs to the
 * execution.
 */
public interface LevelSink {
  boolean level(int level, FrontierView view);
}
