package io.github.semyonsinchenko.ladybug4j.main;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The JVM options a production launch passes, loaded from the one published source: the jar
 * resource {@value #RESOURCE}, one command-line argument per line in its {@code =} form. A
 * launcher, such as the Python package, reads that resource from the distributable jar before it
 * starts a JVM. Native access and the {@code java.nio} opening are required ({@link #required()},
 * in the order startup diagnostics report them); a {@code java -jar} launch gets both from the jar
 * manifest, which the build derives from the same resource. The vector module is optional: without
 * it every Vector API flavor stays off and the scalar loops run, and it can only come from the
 * command line.
 */
final class LaunchJvmOptions {

  /** The resource path of the options, relative to the class path root. */
  static final String RESOURCE = "io/github/semyonsinchenko/ladybug4j/main/jvm-options";

  private static final List<String> ORDERED = load();

  static final String NATIVE_ACCESS = find("--enable-native-access=");
  static final String NIO_OPENING = find("--add-opens=");

  /**
   * The module-path form of the native-access option: the modules that call restricted methods,
   * Arrow's C Data module loading its JNI library among them.
   */
  static final String MODULE_NATIVE_ACCESS =
      "--enable-native-access=io.github.semyonsinchenko.ladybug4j.common,"
          + "io.github.semyonsinchenko.ladybug4j.storage,org.apache.arrow.c";

  /** The module-path form of the {@code java.nio} opening: Arrow's memory module reads buffers. */
  static final String MODULE_NIO_OPENING =
      "--add-opens=java.base/java.nio=org.apache.arrow.memory.core";

  private LaunchJvmOptions() {}

  /** The module-path form of a required option. */
  static String modulePathForm(String option) {
    if (option.equals(NATIVE_ACCESS)) {
      return MODULE_NATIVE_ACCESS;
    }
    return option.equals(NIO_OPENING) ? MODULE_NIO_OPENING : option;
  }

  /** Every launch option in resource order; the list is immutable. */
  static List<String> all() {
    return ORDERED;
  }

  /** The options startup validation requires, in report order. */
  static List<String> required() {
    return List.of(NATIVE_ACCESS, NIO_OPENING);
  }

  private static List<String> load() {
    try (InputStream in = LaunchJvmOptions.class.getClassLoader().getResourceAsStream(RESOURCE)) {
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
