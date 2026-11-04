package io.github.semyonsinchenko.ladybug4j.common.support;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Test-side validation that one module's public contract types and its support catalog agree.
 *
 * <p>For the given area, every public top-level type in the listed packages must have exactly one
 * support entry whose {@code contract} is the type's simple name, and every entry of the area must
 * name exactly one such type. Catalog classes themselves are excluded via {@code excluded}.
 */
public final class ContractCoverage {

  private ContractCoverage() {}

  public static void checkPackages(
      String area,
      ClassLoader loader,
      List<SupportEntry> entries,
      Set<Class<?>> excluded,
      String... packageNames) {
    checkPackages(area, loader, entries, excluded, Set.of(), packageNames);
  }

  /**
   * As {@link #checkPackages(String, ClassLoader, List, Set, String...)}, with {@code
   * entriesWithoutPublicType} exempt from the reverse check: a registered diagnostic contract whose
   * implementation lives in a package that holds definition classes rather than public support
   * contracts. The forward check still requires an entry for every public type of the scanned
   * packages.
   */
  public static void checkPackages(
      String area,
      ClassLoader loader,
      List<SupportEntry> entries,
      Set<Class<?>> excluded,
      Set<String> entriesWithoutPublicType,
      String... packageNames) {
    Set<String> expectedNames = new TreeSet<>();
    Set<String> diagnosticIds = new HashSet<>();
    for (SupportEntry entry : entries) {
      if (!entry.area().equals(area)) {
        continue;
      }
      if (!expectedNames.add(entry.contract())) {
        throw new AssertionError(
            "duplicate support entry for contract " + area + "." + entry.contract());
      }
      if (!diagnosticIds.add(entry.diagnosticId())) {
        throw new AssertionError(
            "duplicate diagnostic identifier within " + area + ": " + entry.diagnosticId());
      }
    }

    Set<String> actualNames = new TreeSet<>();
    for (String packageName : packageNames) {
      for (Class<?> type : publicTopLevelTypes(packageName, loader)) {
        if (excluded.contains(type)) {
          continue;
        }
        if (!actualNames.add(type.getSimpleName())) {
          throw new AssertionError("two public contract types named " + type.getSimpleName());
        }
      }
    }

    Set<String> missingEntries = new TreeSet<>(actualNames);
    missingEntries.removeAll(expectedNames);
    Set<String> missingTypes = new TreeSet<>(expectedNames);
    missingTypes.removeAll(actualNames);
    missingTypes.removeAll(entriesWithoutPublicType);
    if (!missingEntries.isEmpty() || !missingTypes.isEmpty()) {
      throw new AssertionError(
          "support catalog does not match public contracts of "
              + area
              + "; public types without an entry: "
              + missingEntries
              + "; entries without a public type: "
              + missingTypes);
    }
  }

  private static List<Class<?>> publicTopLevelTypes(String packageName, ClassLoader loader) {
    List<Class<?>> types = new ArrayList<>();
    String resourcePath = packageName.replace('.', '/');
    try {
      Enumeration<URL> resources = loader.getResources(resourcePath);
      while (resources.hasMoreElements()) {
        URL url = resources.nextElement();
        List<String> classFileNames = new ArrayList<>();
        switch (url.getProtocol()) {
          case "file" -> {
            try (var stream = Files.list(Path.of(url.toURI()))) {
              stream.forEach(file -> classFileNames.add(file.getFileName().toString()));
            }
          }
          case "jar" -> {
            // The main classes arrive as a jar when a test-fixtures source set depends on them.
            JarURLConnection connection = (JarURLConnection) url.openConnection();
            connection.setUseCaches(false);
            try (JarFile jar = connection.getJarFile()) {
              String prefix = resourcePath + "/";
              for (Enumeration<JarEntry> entries = jar.entries(); entries.hasMoreElements(); ) {
                String entry = entries.nextElement().getName();
                if (entry.startsWith(prefix) && entry.indexOf('/', prefix.length()) < 0) {
                  classFileNames.add(entry.substring(prefix.length()));
                }
              }
            }
          }
          default -> {}
        }
        for (String name : classFileNames) {
          if (!name.endsWith(".class") || name.contains("$") || name.contains("package-info")) {
            continue;
          }
          Class<?> type =
              Class.forName(
                  packageName + "." + name.substring(0, name.length() - 6), false, loader);
          if (Modifier.isPublic(type.getModifiers()) && !type.isMemberClass()) {
            types.add(type);
          }
        }
      }
    } catch (IOException | URISyntaxException | ClassNotFoundException e) {
      throw new AssertionError("cannot enumerate contracts of " + packageName, e);
    }
    return types;
  }
}
