package io.github.semyonsinchenko.ladybug4j.main;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The JVM options every production launch needs, in the order startup diagnostics report them,
 * loaded from the one published source: the jar resource {@value #RESOURCE}, one command-line
 * argument per line in its {@code =} form. A launcher, such as the Python package, reads that
 * resource from the distributable jar before it starts a JVM. A {@code java -jar} launch gets the
 * native-access and {@code java.nio} options from the jar manifest, which the build derives from
 * the same resource; the vector module can only come from the command line.
 */
final class RequiredJvmOptions {

  /** The resource path of the options, relative to the class path root. */
  static final String RESOURCE = "io/github/semyonsinchenko/ladybug4j/main/jvm-options";

  private static final List<String> ORDERED = load();

  static final String VECTOR_MODULE = find("--add-modules=");
  static final String NATIVE_ACCESS = find("--enable-native-access=");
  static final String NIO_OPENING = find("--add-opens=");

  private RequiredJvmOptions() {}

  /** The required options in report order; the list is immutable. */
  static List<String> all() {
    return ORDERED;
  }

  private static List<String> load() {
    try (InputStream in = RequiredJvmOptions.class.getClassLoader().getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException(
            "the required JVM options resource " + RESOURCE + " is missing");
      }
      List<String> options = new ArrayList<>();
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        String option = line.strip();
        if (!option.isEmpty()) {
          options.add(option);
        }
      }
      return List.copyOf(options);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  private static String find(String prefix) {
    for (String option : ORDERED) {
      if (option.startsWith(prefix)) {
        return option;
      }
    }
    throw new IllegalStateException(RESOURCE + " lists no option starting with " + prefix);
  }
}
