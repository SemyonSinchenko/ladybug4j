package io.github.semyonsinchenko.ladybug4j.main;

import java.util.List;

/**
 * The JVM options every production launch needs, in the order startup diagnostics report them. Each
 * option is spelled exactly as it is passed on the {@code java} command line. A {@code java -jar}
 * launch of the distributable jar gets the native-access and {@code java.nio} options from the jar
 * manifest; the vector module can only come from the command line.
 */
final class RequiredJvmOptions {

  static final String VECTOR_MODULE = "--add-modules jdk.incubator.vector";
  static final String NATIVE_ACCESS = "--enable-native-access=ALL-UNNAMED";
  static final String NIO_OPENING = "--add-opens=java.base/java.nio=ALL-UNNAMED";

  private static final List<String> ORDERED = List.of(VECTOR_MODULE, NATIVE_ACCESS, NIO_OPENING);

  private RequiredJvmOptions() {}

  /** The required options in report order; the list is immutable. */
  static List<String> all() {
    return ORDERED;
  }
}
