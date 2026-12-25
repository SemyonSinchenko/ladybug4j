package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.List;

/**
 * The processor's packages, for tests that resolve a support entry's contract name to its class.
 */
public final class ProcessorPackages {

  /** The root package and its sub-packages. */
  public static final List<String> ALL =
      List.of(
          "io.github.semyonsinchenko.ladybug4j.processor",
          "io.github.semyonsinchenko.ladybug4j.processor.accumulate",
          "io.github.semyonsinchenko.ladybug4j.processor.aggregate",
          "io.github.semyonsinchenko.ladybug4j.processor.join",
          "io.github.semyonsinchenko.ladybug4j.processor.recursive",
          "io.github.semyonsinchenko.ladybug4j.processor.result",
          "io.github.semyonsinchenko.ladybug4j.processor.scan",
          "io.github.semyonsinchenko.ladybug4j.processor.sort",
          "io.github.semyonsinchenko.ladybug4j.processor.spi");

  private ProcessorPackages() {}

  /** The class of a support entry's contract name in one of {@link #ALL}. */
  public static Class<?> contractClass(String simpleName) throws ClassNotFoundException {
    for (String packageName : ALL) {
      try {
        return Class.forName(packageName + "." + simpleName);
      } catch (ClassNotFoundException absent) {
        // Try the next package.
      }
    }
    throw new ClassNotFoundException("no processor package declares " + simpleName);
  }
}
