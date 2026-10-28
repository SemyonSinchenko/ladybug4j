package io.github.semyonsinchenko.ladybug4j.common.contract;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The checks of the human-owned contract surface. Each returns its violations, one message per
 * violation naming the file or member, so the guard test and the negative tests share one
 * implementation.
 */
final class ContractSurfaceRules {

  static final String CONTRACT_PACKAGE = "io.github.semyonsinchenko.ladybug4j.common.contract";
  static final String LIST_FILE = "HUMAN_OWNED";
  static final String HASH_FILE = "contract.sha256";

  private static final String HASH_ADVICE =
      "; contract files are human-owned, so only a maintainer may update " + HASH_FILE;

  private static final Pattern HASH_LINE = Pattern.compile("([0-9a-f]{64})  (\\S+)");
  private static final Pattern IMPORT = Pattern.compile("(?m)^\\s*import\\s");
  private static final Pattern FORBIDDEN_KEYWORD =
      Pattern.compile(
          "\\b(if|else|switch|case|for|while|do|throw|try|catch|new|yield|assert|synchronized"
              + "|instanceof)\\b");
  private static final Pattern STATIC_INITIALIZER = Pattern.compile("\\bstatic\\s*\\{");
  private static final Pattern FORBIDDEN_OPERATOR = Pattern.compile("->|\\?");
  private static final Pattern QUALIFIED_TYPE =
      Pattern.compile("\\b((?:[a-z_][a-z0-9_]*\\.)+)[A-Z][A-Za-z0-9_]*");

  private ContractSurfaceRules() {}

  /** The {@code HUMAN_OWNED} entries in file order. */
  static List<String> listedFiles(Path directory) throws IOException {
    List<String> entries = new ArrayList<>();
    for (String line : Files.readAllLines(directory.resolve(LIST_FILE))) {
      if (!line.isBlank()) {
        entries.add(line.strip());
      }
    }
    return entries;
  }

  /** Every Java file is listed in {@code HUMAN_OWNED}, every entry exists, none repeats. */
  static List<String> fileListViolations(Path directory) throws IOException {
    List<String> violations = new ArrayList<>();
    List<String> entries = listedFiles(directory);
    Set<String> seen = new HashSet<>();
    for (String entry : entries) {
      if (!seen.add(entry)) {
        violations.add(LIST_FILE + ": duplicate entry " + entry);
      }
      if (!Files.isRegularFile(directory.resolve(entry))) {
        violations.add(LIST_FILE + ": stale entry " + entry + " names no file");
      }
    }
    try (Stream<Path> files = Files.list(directory)) {
      for (Path file : files.sorted().toList()) {
        String name = file.getFileName().toString();
        if (name.endsWith(".java") && !seen.contains(name)) {
          violations.add(name + ": contract Java file is not listed in " + LIST_FILE);
        }
      }
    }
    return violations;
  }

  /**
   * {@code contract.sha256} has exactly one line per listed file plus {@code HUMAN_OWNED}, sorted
   * by name, and each hash equals the SHA-256 of the file's raw bytes.
   */
  static List<String> hashViolations(Path directory) throws IOException {
    List<String> violations = new ArrayList<>();
    List<String> expectedNames = new ArrayList<>(listedFiles(directory));
    expectedNames.add(LIST_FILE);
    expectedNames = expectedNames.stream().distinct().sorted().toList();
    List<String> names = new ArrayList<>();
    for (String line : Files.readAllLines(directory.resolve(HASH_FILE))) {
      if (line.isEmpty()) {
        continue;
      }
      Matcher matcher = HASH_LINE.matcher(line);
      if (!matcher.matches()) {
        violations.add(HASH_FILE + ": malformed line '" + line + "'");
        continue;
      }
      String name = matcher.group(2);
      names.add(name);
      if (!expectedNames.contains(name)) {
        violations.add(HASH_FILE + ": extra line for " + name);
        continue;
      }
      Path file = directory.resolve(name);
      if (Files.isRegularFile(file) && !matcher.group(1).equals(sha256(file))) {
        violations.add(name + ": SHA-256 differs from " + HASH_FILE + HASH_ADVICE);
      }
    }
    for (String name : expectedNames) {
      if (!names.contains(name)) {
        violations.add(HASH_FILE + ": missing line for " + name + HASH_ADVICE);
      }
    }
    if (!names.equals(names.stream().sorted().toList())) {
      violations.add(HASH_FILE + ": lines are not sorted by file name");
    }
    return violations;
  }

  /** The top-level contract classes named by {@code HUMAN_OWNED}. */
  static List<Class<?>> listedClasses(Path directory) throws IOException {
    List<Class<?>> classes = new ArrayList<>();
    for (String entry : listedFiles(directory)) {
      String simpleName = entry.substring(0, entry.length() - ".java".length());
      try {
        classes.add(Class.forName(CONTRACT_PACKAGE + "." + simpleName));
      } catch (ClassNotFoundException e) {
        throw new IllegalStateException(entry + " has no loadable class", e);
      }
    }
    return classes;
  }

  /** The reflection shape rules over {@code type} and its nested types. */
  static List<String> shapeViolations(Class<?> type) {
    List<String> violations = new ArrayList<>();
    checkShape(type, violations);
    return violations;
  }

  private static void checkShape(Class<?> type, List<String> violations) {
    String where = type.getName();
    if (type.isEnum()) {
      checkEnum(type, violations);
    } else if (type.isRecord()) {
      checkRecord(type, violations);
    } else if (isHolder(type)) {
      checkHolder(type, violations);
    } else {
      violations.add(
          where
              + ": a contract type must be an enum, a record, or a final class with one private"
              + " no-argument constructor");
    }
    for (Class<?> nested : type.getDeclaredClasses()) {
      checkShape(nested, violations);
    }
  }

  private static boolean isHolder(Class<?> type) {
    if (type.isInterface() || !Modifier.isFinal(type.getModifiers())) {
      return false;
    }
    Constructor<?>[] constructors = type.getDeclaredConstructors();
    return constructors.length == 1
        && Modifier.isPrivate(constructors[0].getModifiers())
        && constructors[0].getParameterCount() == 0;
  }

  private static void checkEnum(Class<?> type, List<String> violations) {
    for (Field field : type.getDeclaredFields()) {
      if (field.isSynthetic() || field.isEnumConstant()) {
        continue;
      }
      if (Modifier.isStatic(field.getModifiers())) {
        checkConstant(type, field, violations);
      } else {
        checkInstanceField(type, field, violations);
      }
    }
    for (Object constant : type.getEnumConstants()) {
      if (constant.getClass() != type) {
        violations.add(type.getName() + "." + constant + ": enum constant has a class body");
      }
    }
    for (Method method : type.getDeclaredMethods()) {
      if (method.isSynthetic() || method.isBridge() || isGeneratedEnumMethod(method)) {
        continue;
      }
      checkAccessor(type, method, type.getEnumConstants(), violations);
    }
  }

  private static boolean isGeneratedEnumMethod(Method method) {
    if (!Modifier.isStatic(method.getModifiers())) {
      return false;
    }
    return method.getName().equals("values") && method.getParameterCount() == 0
        || method.getName().equals("valueOf")
            && method.getParameterCount() == 1
            && method.getParameterTypes()[0] == String.class;
  }

  private static void checkRecord(Class<?> type, List<String> violations) {
    Set<String> components = new HashSet<>();
    for (var component : type.getRecordComponents()) {
      components.add(component.getName());
      if (!isAllowedValueType(component.getType())) {
        violations.add(
            type.getName()
                + "."
                + component.getName()
                + ": component type "
                + component.getType().getName()
                + " is not a primitive, String, or contract type");
      }
    }
    for (Field field : type.getDeclaredFields()) {
      if (field.isSynthetic()) {
        continue;
      }
      if (Modifier.isStatic(field.getModifiers())) {
        checkConstant(type, field, violations);
      } else if (!components.contains(field.getName())) {
        violations.add(
            type.getName() + "." + field.getName() + ": field is not a record component");
      }
    }
    for (Method method : type.getDeclaredMethods()) {
      if (method.isSynthetic() || method.isBridge()) {
        continue;
      }
      String name = method.getName();
      boolean generated =
          components.contains(name) && method.getParameterCount() == 0
              || name.equals("toString") && method.getParameterCount() == 0
              || name.equals("hashCode") && method.getParameterCount() == 0
              || name.equals("equals") && method.getParameterCount() == 1;
      if (!generated) {
        violations.add(type.getName() + "." + name + ": method is not a record member");
      }
    }
  }

  private static void checkHolder(Class<?> type, List<String> violations) {
    for (Field field : type.getDeclaredFields()) {
      if (field.isSynthetic()) {
        continue;
      }
      if (Modifier.isStatic(field.getModifiers())) {
        checkConstant(type, field, violations);
      } else {
        violations.add(type.getName() + "." + field.getName() + ": holder has an instance field");
      }
    }
    for (Method method : type.getDeclaredMethods()) {
      if (!method.isSynthetic()) {
        violations.add(type.getName() + "." + method.getName() + ": holder declares a method");
      }
    }
  }

  private static void checkConstant(Class<?> owner, Field field, List<String> violations) {
    int modifiers = field.getModifiers();
    String where = owner.getName() + "." + field.getName();
    if (!Modifier.isFinal(modifiers)) {
      violations.add(where + ": static field is not final");
    }
    if (!isAllowedValueType(field.getType())) {
      violations.add(
          where
              + ": constant type "
              + field.getType().getName()
              + " is not a primitive, String, or contract type");
    }
  }

  private static void checkInstanceField(Class<?> owner, Field field, List<String> violations) {
    int modifiers = field.getModifiers();
    String where = owner.getName() + "." + field.getName();
    if (!Modifier.isPrivate(modifiers) || !Modifier.isFinal(modifiers)) {
      violations.add(where + ": enum field is not private final");
    }
    if (!isAllowedValueType(field.getType())) {
      violations.add(
          where
              + ": field type "
              + field.getType().getName()
              + " is not a primitive, String, or contract type");
    }
  }

  private static boolean isAllowedValueType(Class<?> type) {
    return type.isPrimitive()
        || type == String.class
        || !type.isArray() && type.getPackageName().equals(CONTRACT_PACKAGE);
  }

  /** A public no-argument instance method that returns the field of the same name. */
  private static void checkAccessor(
      Class<?> owner, Method method, Object[] instances, List<String> violations) {
    String where = owner.getName() + "." + method.getName();
    int modifiers = method.getModifiers();
    if (Modifier.isStatic(modifiers)
        || !Modifier.isPublic(modifiers)
        || method.getParameterCount() != 0) {
      violations.add(where + ": method is not a public no-argument accessor");
      return;
    }
    Field field;
    try {
      field = owner.getDeclaredField(method.getName());
    } catch (NoSuchFieldException e) {
      violations.add(where + ": method has no field of the same name");
      return;
    }
    if (Modifier.isStatic(field.getModifiers())) {
      violations.add(where + ": method returns no instance field");
      return;
    }
    field.setAccessible(true);
    method.setAccessible(true);
    for (Object instance : instances) {
      try {
        if (!Objects.equals(method.invoke(instance), field.get(instance))) {
          violations.add(where + ": does not return its field for " + instance);
        }
      } catch (IllegalAccessException | InvocationTargetException e) {
        violations.add(where + ": invocation failed for " + instance + ": " + e);
      }
    }
  }

  /**
   * The source rules: no imports, no control flow or allocation, no static initializer, and no
   * qualified name outside {@code java.lang} and the contract package. Comments and literals are
   * stripped first, because reflection cannot see method bodies and prose must not trip the scan.
   */
  static List<String> sourceViolations(String fileName, String source) {
    List<String> violations = new ArrayList<>();
    String code = stripCommentsAndLiterals(source);
    if (IMPORT.matcher(code).find()) {
      violations.add(fileName + ": contract files must not import");
    }
    Matcher keyword = FORBIDDEN_KEYWORD.matcher(code);
    while (keyword.find()) {
      violations.add(fileName + ": forbidden keyword '" + keyword.group(1) + "'");
    }
    if (STATIC_INITIALIZER.matcher(code).find()) {
      violations.add(fileName + ": static initializer");
    }
    Matcher operator = FORBIDDEN_OPERATOR.matcher(code);
    while (operator.find()) {
      violations.add(fileName + ": forbidden operator '" + operator.group() + "'");
    }
    Matcher qualified = QUALIFIED_TYPE.matcher(code);
    while (qualified.find()) {
      String prefix = qualified.group(1);
      if (!prefix.equals("java.lang.") && !prefix.equals(CONTRACT_PACKAGE + ".")) {
        violations.add(fileName + ": references non-contract type " + qualified.group());
      }
    }
    return violations;
  }

  /** Replaces comments and string/char literals by spaces, keeping line structure. */
  static String stripCommentsAndLiterals(String source) {
    StringBuilder out = new StringBuilder(source.length());
    int i = 0;
    int length = source.length();
    while (i < length) {
      char c = source.charAt(i);
      char next = i + 1 < length ? source.charAt(i + 1) : '\0';
      if (c == '/' && next == '/') {
        while (i < length && source.charAt(i) != '\n') {
          i++;
        }
      } else if (c == '/' && next == '*') {
        i += 2;
        while (i < length
            && !(source.charAt(i) == '*' && i + 1 < length && source.charAt(i + 1) == '/')) {
          out.append(source.charAt(i) == '\n' ? '\n' : ' ');
          i++;
        }
        i += 2;
      } else if (c == '"' || c == '\'') {
        out.append(' ');
        i++;
        while (i < length && source.charAt(i) != c) {
          if (source.charAt(i) == '\\') {
            i++;
          }
          i++;
        }
        i++;
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  static String sha256(Path file) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
