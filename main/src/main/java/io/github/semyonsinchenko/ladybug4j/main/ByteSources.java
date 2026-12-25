package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.storage.LocalFiles;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A database's registered byte sources in registration order, the built-in local files first, and
 * the resolution of a location to the one serving its scheme. Schemes are unique and compare
 * case-insensitively, as URI schemes do.
 *
 * <p>Lifetime: immutable, owned by the database's options.
 */
public final class ByteSources {

  private static final ByteSources BUILT_IN = new ByteSources(List.of(LocalFiles.INSTANCE));

  private final List<ByteSourceProvider> providers;

  private ByteSources(List<ByteSourceProvider> providers) {
    this.providers = providers;
  }

  /** The built-in byte sources only: local files. */
  public static ByteSources builtIn() {
    return BUILT_IN;
  }

  /**
   * These byte sources and then {@code provider}.
   *
   * @throws IllegalArgumentException if a registered source has the same scheme, or the scheme is
   *     not a URI scheme
   * @throws NullPointerException if {@code provider} or its scheme is null
   */
  public ByteSources with(ByteSourceProvider provider) {
    String scheme = provider.scheme();
    if (!isScheme(scheme, 0, scheme.length())) {
      throw new IllegalArgumentException("byte source scheme '" + scheme + "' is not a URI scheme");
    }
    if (find(scheme) != null) {
      throw new IllegalArgumentException("byte source scheme '" + scheme + "' is registered twice");
    }
    List<ByteSourceProvider> next = new ArrayList<>(providers);
    next.add(provider);
    return new ByteSources(List.copyOf(next));
  }

  /**
   * The byte source serving {@code location}: the one of its scheme when it starts with {@code
   * scheme://}, else local files.
   *
   * @throws IllegalArgumentException when no registered byte source serves the scheme
   */
  public ByteSourceProvider forLocation(String location) {
    String scheme = schemeOf(location);
    ByteSourceProvider provider = find(scheme);
    if (provider == null) {
      throw new IllegalArgumentException(
          "no byte source serves '" + scheme + "://' locations; registered: " + schemes());
    }
    return provider;
  }

  /** The registered schemes in registration order. */
  public List<String> schemes() {
    List<String> schemes = new ArrayList<>(providers.size());
    for (ByteSourceProvider provider : providers) {
      schemes.add(provider.scheme());
    }
    return schemes;
  }

  /** The scheme of {@code location}: the part before {@code ://}, or {@code file}. */
  static String schemeOf(String location) {
    int separator = location.indexOf("://");
    return separator > 0 && isScheme(location, 0, separator)
        ? location.substring(0, separator)
        : LocalFiles.SCHEME;
  }

  /** RFC 3986: a letter, then letters, digits, {@code +}, {@code -} or {@code .}. */
  private static boolean isScheme(String text, int start, int end) {
    if (end <= start || !isAsciiLetter(text.charAt(start))) {
      return false;
    }
    for (int i = start + 1; i < end; i++) {
      char c = text.charAt(i);
      if (!isAsciiLetter(c) && !(c >= '0' && c <= '9') && c != '+' && c != '-' && c != '.') {
        return false;
      }
    }
    return true;
  }

  private static boolean isAsciiLetter(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private ByteSourceProvider find(String scheme) {
    String wanted = scheme.toLowerCase(Locale.ROOT);
    for (ByteSourceProvider provider : providers) {
      if (provider.scheme().toLowerCase(Locale.ROOT).equals(wanted)) {
        return provider;
      }
    }
    return null;
  }
}
