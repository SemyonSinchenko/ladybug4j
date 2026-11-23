package io.github.semyonsinchenko.ladybug4j.main;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Fails a test class that leaves adaptive compile threads ({@code ladybug4j-compile-N}) running.
 *
 * <p>Registered for every class of the module through {@code META-INF/services} and Jupiter
 * extension autodetection ({@code junit-platform.properties}). The whole module shares one test
 * JVM, so a {@code CodegenBackend} or {@code Database} that a test never closes keeps its compile
 * threads for the rest of the run; every shared-arena close then handshakes with all of them and
 * the suite slows down by minutes. The check compares the compile threads alive after the class
 * (after its {@code @AfterAll} methods) with those alive before it, and allows {@link
 * #SHUTDOWN_WAIT} for an executor that was shut down to let its threads exit.
 */
public final class CompileThreadLeakExtension implements BeforeAllCallback, AfterAllCallback {
  static final String THREAD_PREFIX = "ladybug4j-compile-";
  static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(2);

  private static final ExtensionContext.Namespace NAMESPACE =
      ExtensionContext.Namespace.create(CompileThreadLeakExtension.class);

  @Override
  public void beforeAll(ExtensionContext context) {
    context.getStore(NAMESPACE).put(context.getUniqueId(), compileThreads());
  }

  @Override
  public void afterAll(ExtensionContext context) throws InterruptedException {
    @SuppressWarnings("unchecked")
    Set<Thread> before = (Set<Thread>) context.getStore(NAMESPACE).remove(context.getUniqueId());
    if (before == null) {
      return;
    }
    List<Thread> leaked = survivors(before, SHUTDOWN_WAIT);
    if (!leaked.isEmpty()) {
      List<String> names = new ArrayList<>();
      for (Thread thread : leaked) {
        names.add(thread.getName());
      }
      throw new AssertionError(
          context.getDisplayName()
              + " left "
              + leaked.size()
              + " compile threads running "
              + names
              + "; close every CodegenBackend and Database the tests create");
    }
  }

  /** The live compile threads. */
  static Set<Thread> compileThreads() {
    Set<Thread> threads = new HashSet<>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && thread.getName().startsWith(THREAD_PREFIX)) {
        threads.add(thread);
      }
    }
    return threads;
  }

  /**
   * The compile threads not in {@code before} that are still alive after waiting up to {@code wait}
   * for them to exit.
   */
  static List<Thread> survivors(Set<Thread> before, Duration wait) throws InterruptedException {
    long deadline = System.nanoTime() + wait.toNanos();
    List<Thread> started = new ArrayList<>();
    for (Thread thread : compileThreads()) {
      if (!before.contains(thread)) {
        started.add(thread);
      }
    }
    List<Thread> alive = new ArrayList<>();
    for (Thread thread : started) {
      long remainingMillis = Math.max(0, (deadline - System.nanoTime()) / 1_000_000);
      if (remainingMillis > 0) {
        thread.join(remainingMillis);
      }
      if (thread.isAlive()) {
        alive.add(thread);
      }
    }
    return alive;
  }
}
