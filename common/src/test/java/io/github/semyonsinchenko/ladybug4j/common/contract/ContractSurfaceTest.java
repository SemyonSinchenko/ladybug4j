package io.github.semyonsinchenko.ladybug4j.common.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Guards the human-owned contract surface: the {@code HUMAN_OWNED} list, the committed {@code
 * contract.sha256}, and the table-only shape of every contract file. The negative cases show that
 * each rule reports its violation.
 */
class ContractSurfaceTest {

  private static final Path CONTRACT_DIRECTORY =
      Path.of("src/main/java/io/github/semyonsinchenko/ladybug4j/common/contract");

  @Test
  void everyContractFileIsListedAndEveryEntryExists() throws IOException {
    assertEquals(List.of(), ContractSurfaceRules.fileListViolations(CONTRACT_DIRECTORY));
    assertEquals(
        List.of("Limits.java", "NativeFormat.java", "SupportStatus.java", "Types.java"),
        ContractSurfaceRules.listedFiles(CONTRACT_DIRECTORY));
  }

  @Test
  void committedHashMatchesTheContractFiles() throws IOException {
    assertEquals(List.of(), ContractSurfaceRules.hashViolations(CONTRACT_DIRECTORY));
  }

  /**
   * Changes 114 and 121 authorized only rows of {@code Types.java} (RECURSIVE_REL, then the support
   * and provenance of the integer widths and SERIAL); the hashes of every other human-owned file
   * are the ones committed before change 114, apart from the edits named next to their hashes.
   */
  @Test
  void typeRowChangesLeaveOtherContractFilesByteIdentical() throws IOException {
    assertEquals(
        "c2ff623d9389b683c795862ac824e880e9902f1f93b7808b4f16626942270629",
        ContractSurfaceRules.sha256(CONTRACT_DIRECTORY.resolve("HUMAN_OWNED")));
    assertEquals(
        // Change 124.4 changed only DEFAULT_QUERY_MEMORY_BYTES to unlimited (LimitsTest pins it).
        "61db4cd29c9b080c8bf48304de3648a6a9b7462ece6560e847932dbe0ef1ee47",
        ContractSurfaceRules.sha256(CONTRACT_DIRECTORY.resolve("Limits.java")));
    assertEquals(
        // Change 122 changed only the ALP compression row (NativeFormatTest pins the rows).
        "00570f3c2fb68ff282daaaa7e2c0015f75d62d6842f8a0a639ef4486c22178fd",
        ContractSurfaceRules.sha256(CONTRACT_DIRECTORY.resolve("NativeFormat.java")));
    assertEquals(
        "bbadda4f615de6d4a82f677c4d48cf51d87fde4bf9c91e1154bb5ad0fd6e3043",
        ContractSurfaceRules.sha256(CONTRACT_DIRECTORY.resolve("SupportStatus.java")));
  }

  @Test
  void contractTypesHaveTableShape() throws IOException {
    List<String> violations = new ArrayList<>();
    for (Class<?> type : ContractSurfaceRules.listedClasses(CONTRACT_DIRECTORY)) {
      violations.addAll(ContractSurfaceRules.shapeViolations(type));
    }
    assertEquals(List.of(), violations);
  }

  @Test
  void contractSourcesContainNoBehavior() throws IOException {
    List<String> violations = new ArrayList<>();
    for (String entry : ContractSurfaceRules.listedFiles(CONTRACT_DIRECTORY)) {
      String source = Files.readString(CONTRACT_DIRECTORY.resolve(entry), StandardCharsets.UTF_8);
      violations.addAll(ContractSurfaceRules.sourceViolations(entry, source));
    }
    assertEquals(List.of(), violations);
  }

  @Test
  void unlistedStaleAndDuplicateEntriesAreReported(@TempDir Path directory) throws IOException {
    Files.writeString(directory.resolve("Types.java"), "");
    Files.writeString(directory.resolve("Extra.java"), "");
    Files.writeString(directory.resolve("HUMAN_OWNED"), "Types.java\nGone.java\nTypes.java\n");
    assertEquals(
        List.of(
            "HUMAN_OWNED: stale entry Gone.java names no file",
            "HUMAN_OWNED: duplicate entry Types.java",
            "Extra.java: contract Java file is not listed in HUMAN_OWNED"),
        ContractSurfaceRules.fileListViolations(directory));
  }

  @Test
  void editedFileWithoutHashUpdateIsReportedByName(@TempDir Path directory) throws IOException {
    writeHashedContract(directory);
    assertEquals(List.of(), ContractSurfaceRules.hashViolations(directory));

    Files.writeString(directory.resolve("Types.java"), "class Types {}\n ");
    List<String> violations = ContractSurfaceRules.hashViolations(directory);
    assertEquals(1, violations.size(), violations.toString());
    assertTrue(violations.get(0).startsWith("Types.java: SHA-256 differs"), violations.toString());
    assertTrue(violations.get(0).contains("only a maintainer"), violations.toString());

    writeHashedContract(directory);
    Files.writeString(directory.resolve("HUMAN_OWNED"), "Types.java\n\n");
    assertTrue(
        ContractSurfaceRules.hashViolations(directory).get(0).startsWith("HUMAN_OWNED: SHA-256"));
  }

  @Test
  void missingExtraAndUnsortedHashLinesAreReported(@TempDir Path directory) throws IOException {
    writeHashedContract(directory);
    String hashOfList = ContractSurfaceRules.sha256(directory.resolve("HUMAN_OWNED"));
    String hashOfTypes = ContractSurfaceRules.sha256(directory.resolve("Types.java"));

    Files.writeString(directory.resolve("contract.sha256"), hashOfList + "  HUMAN_OWNED\n");
    assertTrue(
        ContractSurfaceRules.hashViolations(directory)
            .get(0)
            .startsWith("contract.sha256: missing line for Types.java"));

    Files.writeString(
        directory.resolve("contract.sha256"),
        hashOfList
            + "  HUMAN_OWNED\n"
            + hashOfTypes
            + "  Types.java\n"
            + hashOfTypes
            + "  X.java\n");
    assertEquals(
        List.of("contract.sha256: extra line for X.java"),
        ContractSurfaceRules.hashViolations(directory));

    Files.writeString(
        directory.resolve("contract.sha256"),
        hashOfTypes + "  Types.java\n" + hashOfList + "  HUMAN_OWNED\n");
    assertEquals(
        List.of("contract.sha256: lines are not sorted by file name"),
        ContractSurfaceRules.hashViolations(directory));

    Files.writeString(directory.resolve("contract.sha256"), "not a hash line\n");
    assertTrue(
        ContractSurfaceRules.hashViolations(directory)
            .get(0)
            .startsWith("contract.sha256: malformed line"));
  }

  @Test
  void sourceScanReportsBehaviorImportsAndForeignTypes() {
    assertViolation("import java.util.List;\nenum A { X }", "must not import");
    assertViolation("enum A { X; public int a() { if (true) return 1; return 2; } }", "'if'");
    assertViolation(
        "enum A { X; public int a() { return switch (this) { default -> 1; }; } }", "'switch'");
    assertViolation("enum A { X; public int a() { for (;;) {} } }", "'for'");
    assertViolation("enum A { X; public int a() { while (true) {} } }", "'while'");
    assertViolation("enum A { X; public int a() { do {} while (true); } }", "'do'");
    assertViolation("enum A { X; public int a() { throw new Error(); } }", "'throw'");
    assertViolation("enum A { X; public int a() { try { return 1; } finally {} } }", "'try'");
    assertViolation("enum A { X; private final Object o = new Object(); }", "'new'");
    assertViolation("enum A { X; static final int C; static { C = 1; } }", "static initializer");
    assertViolation("enum A { X; public int a() { return b ? 1 : 2; } }", "operator '?'");
    assertViolation(
        "enum A { X; private final java.util.List<String> l = null; }",
        "non-contract type java.util.List");
    assertViolation(
        "enum A { X; private final java.lang.reflect.Field f = null; }",
        "non-contract type java.lang.reflect.Field");
    assertViolation(
        "enum A { X; private final"
            + " io.github.semyonsinchenko.ladybug4j.common.compat.StableCode c = null; }",
        "non-contract type io.github.semyonsinchenko.ladybug4j.common.compat.StableCode");
  }

  @Test
  void sourceScanIgnoresCommentsAndLiterals() {
    String source =
        """
        package io.github.semyonsinchenko.ladybug4j.common.contract;
        /** If a {@link java.util.List} is new, for example, switch it. */
        enum A {
          // while true do try
          X("if for new ? -> java.util.List", 'x');
          private final String s;
          private final char c;
          A(String s, char c) { this.s = s; this.c = c; }
          public String s() { return s; }
          public java.lang.String t() { return io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.ANY.name(); }
        }
        """;
    assertEquals(List.of(), ContractSurfaceRules.sourceViolations("A.java", source));
  }

  @Test
  void reflectionReportsNonTableTypes() {
    assertShapeViolation(NotAType.class, "must be an enum, a record, or a final class");
    assertShapeViolation(PublicConstructorHolder.class, "must be an enum, a record");
    assertShapeViolation(MutableField.class, "MutableField.count: enum field is not private final");
    assertShapeViolation(StaticMutable.class, "StaticMutable.counter: static field is not final");
    assertShapeViolation(ForeignField.class, "field type java.util.List is not a primitive");
    assertShapeViolation(ArrayConstant.class, "constant type [I is not a primitive");
    assertShapeViolation(ComputingAccessor.class, "code: does not return its field for A");
    assertShapeViolation(UnmatchedMethod.class, "other: method has no field of the same name");
    assertShapeViolation(ArgumentMethod.class, "code: method is not a public no-argument");
    assertShapeViolation(ConstantBody.class, "ConstantBody.A: enum constant has a class body");
    assertShapeViolation(HolderWithMethod.class, "compute: holder declares a method");
    assertShapeViolation(RecordWithMethod.class, "twice: method is not a record member");
    assertShapeViolation(OuterHolder.class, "Inner: a contract type must be");
  }

  @Test
  void reflectionAcceptsATableShapedEnum() {
    assertEquals(List.of(), ContractSurfaceRules.shapeViolations(GoodTable.class));
    assertEquals(List.of(), ContractSurfaceRules.shapeViolations(GoodRecord.class));
  }

  private static void writeHashedContract(Path directory) throws IOException {
    Files.writeString(directory.resolve("Types.java"), "class Types {}\n");
    Files.writeString(directory.resolve("HUMAN_OWNED"), "Types.java\n");
    Files.writeString(
        directory.resolve("contract.sha256"),
        ContractSurfaceRules.sha256(directory.resolve("HUMAN_OWNED"))
            + "  HUMAN_OWNED\n"
            + ContractSurfaceRules.sha256(directory.resolve("Types.java"))
            + "  Types.java\n");
  }

  private static void assertViolation(String source, String expected) {
    List<String> violations = ContractSurfaceRules.sourceViolations("A.java", source);
    assertTrue(
        violations.stream().anyMatch(v -> v.startsWith("A.java: ") && v.contains(expected)),
        "expected '" + expected + "' in " + violations);
  }

  private static void assertShapeViolation(Class<?> type, String expected) {
    List<String> violations = ContractSurfaceRules.shapeViolations(type);
    assertTrue(
        violations.stream().anyMatch(v -> v.contains(expected)),
        "expected '" + expected + "' in " + violations);
  }

  interface NotAType {}

  static final class PublicConstructorHolder {
    public PublicConstructorHolder() {}
  }

  enum MutableField {
    A;
    int count;
  }

  enum StaticMutable {
    A;
    static int counter;
  }

  enum ForeignField {
    A;
    private final List<String> values = List.of();
  }

  enum ArrayConstant {
    A;
    static final int[] CODES = {1};
  }

  enum ComputingAccessor {
    A(1);
    private final int code;

    ComputingAccessor(int code) {
      this.code = code;
    }

    public int code() {
      return code + 1;
    }
  }

  enum UnmatchedMethod {
    A;

    public int other() {
      return 1;
    }
  }

  enum ArgumentMethod {
    A(1);
    private final int code;

    ArgumentMethod(int code) {
      this.code = code;
    }

    public int code(int offset) {
      return code + offset;
    }
  }

  enum ConstantBody {
    A {};
  }

  static final class HolderWithMethod {
    private HolderWithMethod() {}

    static int compute() {
      return 1;
    }
  }

  record RecordWithMethod(int code) {
    int twice() {
      return code * 2;
    }
  }

  static final class OuterHolder {
    private OuterHolder() {}

    static class Inner {}
  }

  enum GoodTable {
    A(1, "a", Types.TypeSupport.QUERY),
    B(2, "b", Types.TypeSupport.NONE);

    static final int LIMIT = 3;

    private final int code;
    private final String label;
    private final Types.TypeSupport support;

    GoodTable(int code, String label, Types.TypeSupport support) {
      this.code = code;
      this.label = label;
      this.support = support;
    }

    public int code() {
      return code;
    }

    public String label() {
      return label;
    }

    public Types.TypeSupport support() {
      return support;
    }
  }

  record GoodRecord(int code, Types.ArrowFormat format) {}
}
