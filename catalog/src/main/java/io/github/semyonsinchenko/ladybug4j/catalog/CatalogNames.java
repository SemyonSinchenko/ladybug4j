package io.github.semyonsinchenko.ladybug4j.catalog;

/**
 * The one native name comparison of the catalog: {@code case_insensitive_map} orders and compares
 * names byte-by-byte through C-locale {@code tolower}, which folds exactly ASCII {@code A-Z}; UTF-8
 * continuation bytes pass through untouched. Decoding-time duplicate checks, snapshot lookup, and
 * report rendering all use this comparator so they cannot drift apart (design D3).
 */
public final class CatalogNames {

  private CatalogNames() {}

  /** The native fold of one catalog name: ASCII {@code A-Z} lowercased, everything else kept. */
  public static String fold(String name) {
    StringBuilder out = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      out.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
    }
    return out.toString();
  }

  /** Whether two names collide under the native fold. */
  public static boolean equal(String left, String right) {
    return fold(left).equals(fold(right));
  }
}
