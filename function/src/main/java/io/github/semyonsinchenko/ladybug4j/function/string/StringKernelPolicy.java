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

  /**
   * One shape bucket. Bounds are inclusive. {@code note} names the measurement behind the row, or
   * why a row whose margin was met stays scalar.
   */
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
      String id,
      String note) {
    public MatrixRow {
      if (operation == null
          || selectionForm == null
          || path == null
          || id == null
          || id.isBlank()
          || note == null
          || note.isBlank()) {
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

    boolean matches(
        Operation shapeOperation,
        int haystackLength,
        int needleLength,
        SelectionForm shapeSelection,
        int selectedPercent,
        int nullPercent) {
      return operation == shapeOperation
          && selectionForm == shapeSelection
          && haystackLength >= minimumHaystackLength
          && haystackLength <= maximumHaystackLength
          && needleLength >= minimumNeedleLength
          && needleLength <= maximumNeedleLength
          && selectedPercent >= minimumSelectedPercent
          && selectedPercent <= maximumSelectedPercent
          && nullPercent >= minimumNullPercent
          && nullPercent <= maximumNullPercent;
    }
  }

  /**
   * One dispatch outcome. Every decision {@link #decide} returns is precomputed - one per matrix
   * row and path plus one per fixed scalar reason - so dispatch allocates nothing and callers may
   * record decisions by reference.
   */
  public record Decision(Path path, String reason, String matrixRow) {}

  private static final Decision INDEXED_SCALAR =
      scalar("indexed selection requires scalar row order", "none");
  private static final Decision UNCONFIRMED_SCALAR =
      scalar("operands are not confirmed ASCII", "none");
  private static final Decision EVERYWHERE_SCALAR = scalar("scalar-everywhere policy", "none");
  private static final Decision MACHINE_SCALAR =
      scalar("current machine does not match measured machine", "none");
  private static final Decision UNMATCHED_SCALAR =
      scalar("no measured matrix row matches the input shape", "none");

  /** Facts of the stage-08 measurement target, not facts detected while this class initializes. */
  public static final MachineFacts BASELINE = new MachineFacts("x86_64-linux", 25, 256);

  public static final int WARMUP_ITERATIONS = 5;
  public static final int SAMPLE_ITERATIONS = 10;
  public static final double MINIMUM_MARGIN_PERCENT = 10.0;

  private static final List<MatrixRow> CONSERVATIVE_MATRIX = conservativeMatrix();

  private final MachineFacts measuredMachine;
  private final List<MatrixRow> matrix;
  private final MatrixRow[] rows;
  private final Decision[] rowDecisions;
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
    this.rows = this.matrix.toArray(new MatrixRow[0]);
    this.rowDecisions = new Decision[rows.length];
    for (int i = 0; i < rows.length; i++) {
      MatrixRow row = rows[i];
      boolean marginMet = row.medianImprovementPercent() >= row.requiredMarginPercent();
      if (row.path() == Path.VECTOR && marginMet) {
        rowDecisions[i] =
            new Decision(
                Path.VECTOR, "measured median improvement met the required margin", row.id());
      } else if (marginMet) {
        rowDecisions[i] = scalar("measured row pinned to scalar: " + row.note(), row.id());
      } else {
        rowDecisions[i] =
            scalar(
                "measured median improvement did not meet the required margin: " + row.note(),
                row.id());
      }
    }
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
    if (shape == null) {
      throw new IllegalArgumentException("decision inputs must be non-null");
    }
    return decide(
        machine,
        shape.operation(),
        shape.haystackLength(),
        shape.needleLength(),
        shape.selectionForm(),
        shape.selectedPercent(),
        shape.nullPercent(),
        haystackFact,
        needleFact);
  }

  /**
   * {@link #decide(MachineFacts, Shape, StringEncodingFact, StringEncodingFact)} over the shape's
   * components, for per-morsel dispatch without a {@link Shape} object. Returns a precomputed
   * decision and allocates nothing.
   */
  public Decision decide(
      MachineFacts machine,
      Operation operation,
      int haystackLength,
      int needleLength,
      SelectionForm selectionForm,
      int selectedPercent,
      int nullPercent,
      StringEncodingFact haystackFact,
      StringEncodingFact needleFact) {
    if (machine == null
        || operation == null
        || selectionForm == null
        || haystackFact == null
        || needleFact == null) {
      throw new IllegalArgumentException("decision inputs must be non-null");
    }
    if (selectionForm == SelectionForm.INDEXED) {
      return INDEXED_SCALAR;
    }
    if (!haystackFact.permitsAsciiFastPath() || !needleFact.permitsAsciiFastPath()) {
      return UNCONFIRMED_SCALAR;
    }
    if (scalarEverywhere) return EVERYWHERE_SCALAR;
    if (!measuredMachine.equals(machine)) {
      return MACHINE_SCALAR;
    }
    for (int i = 0; i < rows.length; i++) {
      MatrixRow row = rows[i];
      if (row.matches(
          operation, haystackLength, needleLength, selectionForm, selectedPercent, nullPercent)) {
        return rowDecisions[i];
      }
    }
    return UNMATCHED_SCALAR;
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

  /** One focused-measurement result for an {@code ALL}, null-free bucket. */
  private record Measured(
      Operation operation, int haystackBucket, int needleBucket, double improvement, String note) {}

  /**
   * Median improvements of the vector over the scalar path from the stage-15 JMH smoke run (one
   * 2,048-row ASCII morsel, {@code ALL}, no nulls; see that change's design "Measurements"). All
   * stay scalar: the vector kernels' masked tail loads and mask comparisons allocate per row on
   * this JDK, and only exact multiples of the 32-byte vector avoid them.
   */
  private static List<Measured> smokeMeasurements() {
    return List.of(
        new Measured(Operation.EQUALS, 0, 1, -220.0, "jmh smoke: length 8"),
        new Measured(Operation.EQUALS, 1, 2, -27.9, "jmh smoke: lengths 20, 32, 40"),
        new Measured(
            Operation.EQUALS,
            2,
            2,
            54.3,
            "jmh smoke: lengths 100, 128; the vector path allocates per row at lengths that are"
                + " not multiples of the vector width"),
        new Measured(Operation.CONTAINS, 0, 1, -158.0, "jmh smoke: haystack 8, needle 3"),
        new Measured(Operation.CONTAINS, 1, 1, -14.9, "jmh smoke: haystack 32, needle 3"),
        new Measured(Operation.CONTAINS, 1, 2, -135.0, "jmh smoke: haystack 32, needle 20"),
        new Measured(Operation.CONTAINS, 2, 1, -5.1, "jmh smoke: haystack 128, needle 3"),
        new Measured(Operation.CONTAINS, 2, 2, -88.1, "jmh smoke: haystack 128, needle 20"));
  }

  private static final String SMOKE_ID = "smoke-20261026";

  private static List<MatrixRow> conservativeMatrix() {
    ArrayList<MatrixRow> rows = new ArrayList<>();
    List<Measured> measurements = smokeMeasurements();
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
              Measured measured = null;
              if (selection == SelectionForm.ALL && nulls == 0) {
                for (Measured candidate : measurements) {
                  if (candidate.operation() == operation
                      && candidate.haystackBucket() == haystack
                      && candidate.needleBucket() == needle) {
                    measured = candidate;
                  }
                }
              }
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
                      + "-"
                      + (measured == null ? "unmeasured" : SMOKE_ID);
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
                      measured == null ? 0.0 : measured.improvement(),
                      MINIMUM_MARGIN_PERCENT,
                      Path.SCALAR,
                      id,
                      measured == null ? "not measured" : measured.note()));
            }
          }
        }
      }
    }
    return List.copyOf(rows);
  }
}
