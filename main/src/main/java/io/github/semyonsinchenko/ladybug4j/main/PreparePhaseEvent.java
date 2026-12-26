package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * One phase of {@link Connection#prepare(String)}. Disabled unless a recording enables it, for
 * example with {@code benchmark/perf/ladybug4j.jfc}.
 */
@Name("ladybug4j.PreparePhase")
@Label("Prepare Phase")
@Category({"Ladybug4j", "Main"})
@Description("One phase of statement preparation")
@StackTrace(false)
@Enabled(false)
final class PreparePhaseEvent extends jdk.jfr.Event {

  /** The prepare phases in execution order. */
  enum Phase {
    PARSE,
    BIND,
    STATISTICS,
    PLAN,
    OPTIMIZE,
    MAP,
    CODEGEN
  }

  @Label("Statement ID")
  long statementId;

  @Label("Phase")
  String phase;

  @Label("Failed")
  @Description("The phase threw; no later phase of the statement ran")
  boolean failed;

  /**
   * Times the phases of one prepare: {@link #begin} commits the running phase and starts the next;
   * {@link #end} commits the running phase, marked failed or not.
   */
  static final class Recorder {

    private final long statementId;
    private PreparePhaseEvent current;

    Recorder(long statementId) {
      this.statementId = statementId;
    }

    void begin(Phase phase) {
      end(false);
      if (!PlatformSupport.JFR) {
        return;
      }
      current = new PreparePhaseEvent();
      current.statementId = statementId;
      current.phase = phase.name();
      current.begin();
    }

    void end(boolean failed) {
      PreparePhaseEvent event = current;
      if (event == null) {
        return;
      }
      current = null;
      event.end();
      if (event.shouldCommit()) {
        event.failed = failed;
        event.commit();
      }
    }
  }
}
