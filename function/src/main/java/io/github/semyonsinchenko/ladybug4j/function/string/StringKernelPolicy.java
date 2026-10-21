package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import java.util.ArrayList;
import java.util.List;

/** Checked-in deterministic dispatch facts and measured matrix rows for string kernels. */
public final class StringKernelPolicy {
  public enum Path {
    VECTOR,
    SCALAR
  }

  public enum Operation {
    EQUALS,
    CONTAINS
  }

  public record MachineFacts(String cpu, int jdkFeature, int vectorBits) {
    public MachineFacts {
      if (cpu == null || cpu.isBlank() || jdkFeature <= 0 || vectorBits <= 0) {
        throw new IllegalArgumentException("invalid machine facts");
      }
    }
  }

  public record Shape(
      Operation operation,
      int haystackLength,
      int needleLength,
      SelectionForm selectionForm,
      int selectedPercent,
      int nullPercent) {
    public Shape {
      if (operation == null || selectionForm == null) throw new IllegalArgumentException("shape");
      if (haystackLength < 0 || needleLength < 0) {
        throw new IllegalArgumentException("negative length");
      }
      if (selectedPercent < 0 || selectedPercent > 100 || nullPercent < 0 || nullPercent > 100) {
        throw new IllegalArgumentException("density must be in [0, 100]");
      }
    }
  }

  /** One measured shape bucket. Bounds are inclusive. */
  public record MatrixRow(
      Operation operation,
      int minimumHaystackLength,
      int maximumHaystackLength,
      int minimumNeedleLength,
      int maximumNeedleLength,
      SelectionForm selectionForm,
      int minimumSelectedPercent,
      int maximumSelectedPercent,
      int minimumNullPercent,
      int maximumNullPercent,
      double medianImprovementPercent,
      double requiredMarginPercent,
      Path path,
      String id) {
    public MatrixRow {
      if (operation == null
          || selectionForm == null
          || path == null
          || id == null
          || id.isBlank()) {
        throw new IllegalArgumentException("matrix row fields must be present");
      }
      if (minimumHaystackLength < 0
          || minimumHaystackLength > maximumHaystackLength
          || minimumNeedleLength < 0
          || minimumNeedleLength > maximumNeedleLength
          || minimumSelectedPercent < 0
          || minimumSelectedPercent > maximumSelectedPercent
          || maximumSelectedPercent > 100
          || minimumNullPercent < 0
          || minimumNullPercent > maximumNullPercent
          || maximumNullPercent > 100) {
        throw new IllegalArgumentException("invalid matrix row bounds");
      }
      if (!Double.isFinite(medianImprovementPercent)
          || !Double.isFinite(requiredMarginPercent)
          || requiredMarginPercent < 0) {
        throw new IllegalArgumentException("invalid matrix row margin");
      }
    }

    boolean matches(Shape shape) {
      return operation == shape.operation()
          && selectionForm == shape.selectionForm()
          && shape.haystackLength() >= minimumHaystackLength
          && shape.haystackLength() <= maximumHaystackLength
          && shape.needleLength() >= minimumNeedleLength
          && shape.needleLength() <= maximumNeedleLength
          && shape.selectedPercent() >= minimumSelectedPercent
          && shape.selectedPercent() <= maximumSelectedPercent
          && shape.nullPercent() >= minimumNullPercent
          && shape.nullPercent() <= maximumNullPercent;
    }
  }

  public record Decision(Path path, String reason, String matrixRow) {}

  /** Facts of the stage-08 measurement target, not facts detected while this class initializes. */
  public static final MachineFacts BASELINE = new MachineFacts("x86_64-linux", 25, 256);

  public static final int WARMUP_ITERATIONS = 5;
  public static final int SAMPLE_ITERATIONS = 10;
  public static final double MINIMUM_MARGIN_PERCENT = 10.0;

  private static final List<MatrixRow> CONSERVATIVE_MATRIX = conservativeMatrix();

  private final MachineFacts measuredMachine;
  private final List<MatrixRow> matrix;
  private final boolean scalarEverywhere;

  public StringKernelPolicy() {
    this(BASELINE, CONSERVATIVE_MATRIX, false);
  }

  private StringKernelPolicy(
      MachineFacts measuredMachine, List<MatrixRow> matrix, boolean scalarEverywhere) {
    if (measuredMachine == null || matrix == null || matrix.stream().anyMatch(row -> row == null)) {
      throw new IllegalArgumentException("policy facts and matrix must be non-null");
    }
    this.measuredMachine = measuredMachine;
    this.matrix = List.copyOf(matrix);
    this.scalarEverywhere = scalarEverywhere;
  }

  public static StringKernelPolicy scalarEverywhere() {
    return new StringKernelPolicy(BASELINE, CONSERVATIVE_MATRIX, true);
  }

  /** Runtime facts are inputs to dispatch and never change the checked-in baseline. */
  public static MachineFacts currentMachineFacts() {
    return new MachineFacts(
        normalizedArchitecture(),
        Runtime.version().feature(),
        AsciiVectorKernels.SPECIES.vectorBitSize());
  }

  /** Test seam for proving attribution with a genuinely margin-qualified row. */
  static StringKernelPolicy measuredForTests(MachineFacts machine, MatrixRow row) {
    return new StringKernelPolicy(machine, List.of(row), false);
  }

  public Decision decide(
      MachineFacts machine,
      Shape shape,
      StringEncodingFact haystackFact,
      StringEncodingFact needleFact) {
    if (machine == null || shape == null || haystackFact == null || needleFact == null) {
      throw new IllegalArgumentException("decision inputs must be non-null");
    }
    if (shape.selectionForm() == SelectionForm.INDEXED) {
      return scalar("indexed selection requires scalar row order", "none");
    }
    if (!haystackFact.permitsAsciiFastPath() || !needleFact.permitsAsciiFastPath()) {
      return scalar("operands are not confirmed ASCII", "none");
    }
    if (scalarEverywhere) return scalar("scalar-everywhere policy", "none");
    if (!measuredMachine.equals(machine)) {
      return scalar("current machine does not match measured machine", "none");
    }
    for (MatrixRow row : matrix) {
      if (!row.matches(shape)) continue;
      if (row.path() == Path.VECTOR
          && row.medianImprovementPercent() >= row.requiredMarginPercent()) {
        return new Decision(
            Path.VECTOR, "measured median improvement met the required margin", row.id());
      }
      return scalar("measured median improvement did not meet the required margin", row.id());
    }
    return scalar("no measured matrix row matches the input shape", "none");
  }

  public List<MatrixRow> matrix() {
    return matrix;
  }

  private static Decision scalar(String reason, String row) {
    return new Decision(Path.SCALAR, reason, row);
  }

  private static String normalizedArchitecture() {
    String architecture =
        System.getProperty("os.arch", "unknown").toLowerCase(java.util.Locale.ROOT);
    String os = System.getProperty("os.name", "unknown").toLowerCase(java.util.Locale.ROOT);
    String normalizedOs = os.contains("linux") ? "linux" : os.replaceAll("[^a-z0-9]+", "-");
    String normalizedArchitecture =
        switch (architecture) {
          case "amd64", "x86_64" -> "x86_64";
          default -> architecture;
        };
    return normalizedArchitecture + "-" + normalizedOs;
  }

  private static List<MatrixRow> conservativeMatrix() {
    ArrayList<MatrixRow> rows = new ArrayList<>();
    int[][] haystackBuckets = {{0, 15}, {16, 63}, {64, Integer.MAX_VALUE}};
    int[][] needleBuckets = {{0, 0}, {1, 15}, {16, Integer.MAX_VALUE}};
    int[][] nullBuckets = {{0, 0}, {1, 100}};
    for (Operation operation : Operation.values()) {
      for (int haystack = 0; haystack < haystackBuckets.length; haystack++) {
        for (int needle = 0; needle < needleBuckets.length; needle++) {
          for (SelectionForm selection : List.of(SelectionForm.ALL, SelectionForm.BITMASK)) {
            for (int nulls = 0; nulls < nullBuckets.length; nulls++) {
              int minimumSelected = selection == SelectionForm.ALL ? 100 : 0;
              int maximumSelected = 100;
              String id =
                  operation.name().toLowerCase(java.util.Locale.ROOT)
                      + "-h"
                      + haystack
                      + "-n"
                      + needle
                      + "-"
                      + selection.name().toLowerCase(java.util.Locale.ROOT)
                      + "-null"
                      + nulls
                      + "-unmeasured";
              rows.add(
                  new MatrixRow(
                      operation,
                      haystackBuckets[haystack][0],
                      haystackBuckets[haystack][1],
                      needleBuckets[needle][0],
                      needleBuckets[needle][1],
                      selection,
                      minimumSelected,
                      maximumSelected,
                      nullBuckets[nulls][0],
                      nullBuckets[nulls][1],
                      0.0,
                      MINIMUM_MARGIN_PERCENT,
                      Path.SCALAR,
                      id));
            }
          }
        }
      }
    }
    return List.copyOf(rows);
  }
}
