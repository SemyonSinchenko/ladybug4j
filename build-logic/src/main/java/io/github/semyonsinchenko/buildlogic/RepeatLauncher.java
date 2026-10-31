package io.github.semyonsinchenko.buildlogic;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

import java.io.PrintStream;
import java.io.PrintWriter;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;

/**
 * Main class of one {@code repeatTest} repetition: runs one test class, or one method of it,
 * through the JUnit Platform and exits with {@link #PASSED}, {@link #FAILED}, or {@link #NO_TESTS}.
 * It runs on the module's test runtime classpath, which always carries {@code
 * junit-platform-launcher}; build-logic only compiles against it.
 */
public final class RepeatLauncher {

  static final int PASSED = 0;
  static final int FAILED = 1;
  static final int NO_TESTS = 3;

  /** Prefix of the line that carries the first failure; the task copies from it into its report. */
  static final String FIRST_FAILURE = "repeat-first-failure:";

  private RepeatLauncher() {}

  public static void main(String[] args) {
    if (args.length < 1 || args.length > 2) {
      System.err.println("usage: RepeatLauncher <test class> [<method>]");
      System.exit(2);
    }
    System.exit(run(args[0], args.length == 2 ? args[1] : null, System.out));
  }

  static int run(String className, String methodName, PrintStream out) {
    LauncherDiscoveryRequest request =
        LauncherDiscoveryRequestBuilder.request()
            .selectors(
                methodName == null
                    ? selectClass(className)
                    : selectMethod(className + "#" + methodName))
            .build();
    SummaryGeneratingListener listener = new SummaryGeneratingListener();
    LauncherFactory.create().execute(request, listener);
    TestExecutionSummary summary = listener.getSummary();
    PrintWriter writer = new PrintWriter(out, true);
    summary.printTo(writer);
    if (summary.getTotalFailureCount() > 0) {
      TestExecutionSummary.Failure first = summary.getFailures().getFirst();
      writer.println(FIRST_FAILURE + " " + first.getTestIdentifier().getDisplayName());
      first.getException().printStackTrace(writer);
      writer.flush();
      return FAILED;
    }
    if (summary.getTestsSucceededCount() == 0) {
      writer.println("no test matched " + className + (methodName == null ? "" : "#" + methodName));
      return NO_TESTS;
    }
    return PASSED;
  }
}
