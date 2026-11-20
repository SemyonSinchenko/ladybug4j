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

  private static final Decision UNCONFIRMED_SCALAR =
      scalar("operands are not confirmed ASCII", "none");
  private static final Decision EVERYWHERE_SCALAR = scalar("scalar-everywhere policy", "none");
  private static final Decision MACHINE_SCALAR =
      scalar("current machine does not match measured machine", "none");
  private static final Decision UNMATCHED_SCALAR =
      scalar("no measured matrix row matches the input shape", "none");

  /**
   * Facts of the machine the matrix was measured on (AWS {@code c7i.4xlarge}, whose preferred byte
   * species is 512 bits), not facts detected while this class initializes. A machine with another
   * vector width, such as a 256-bit laptop, dispatches scalar.
   */
  public static final MachineFacts BASELINE = new MachineFacts("x86_64-linux", 25, 512);

  /**
   * The JMH {@code grid} preset of the measurement: 3 warm-up and 2 forks x 5 sample iterations.
   */
  public static final int WARMUP_ITERATIONS = 3;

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

  /** Test seam for proving attribution with genuinely margin-qualified rows. */
  static StringKernelPolicy measuredForTests(MachineFacts machine, MatrixRow... rows) {
    return new StringKernelPolicy(machine, List.of(rows), false);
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

  /**
   * One bucket of the change 135.12 grid: the median and the worst improvement of the vector over
   * the scalar path across the bucket's measured lengths ({@code lengths}, haystack or
   * haystack:needle), for one selection form and null bucket.
   */
  private record Measured(
      Operation operation,
      int haystackBucket,
      int needleBucket,
      SelectionForm form,
      int nullBucket,
      double medianImprovement,
      double worstImprovement,
      String lengths) {

    /** Design D2: the median meets the margin and no measured length loses by more than it. */
    Path path() {
      return medianImprovement >= MINIMUM_MARGIN_PERCENT
              && worstImprovement >= -MINIMUM_MARGIN_PERCENT
          ? Path.VECTOR
          : Path.SCALAR;
    }

    String note() {
      return "jmh grid: lengths "
          + lengths
          + ", worst length "
          + worstImprovement
          + " %"
          + (path() == Path.SCALAR && medianImprovement >= MINIMUM_MARGIN_PERCENT
              ? "; a measured length loses by more than the margin"
              : "");
    }
  }

  /**
   * Improvements, (scalar - vector) / scalar in percent, from the change 135.12 JMH grid ({@code
   * StringKernelBenchmark}, preset {@code grid}, GC profiler; one 2,048-row ASCII morsel; {@code
   * BITMASK} and {@code INDEXED} select a random half of the rows, {@code null1} is 10 % nulls) on
   * {@link #BASELINE}. Both paths allocate the same per-morsel constant (32 B per operation) in
   * every cell. See that change's design "Results".
   */
  private static List<Measured> gridMeasurements() {
    return List.of(
        new Measured(Operation.EQUALS, 0, 1, SelectionForm.ALL, 0, 13.2, -8.9, "8, 15"),
        new Measured(Operation.EQUALS, 0, 1, SelectionForm.ALL, 1, 16.8, 1.1, "8, 15"),
        new Measured(Operation.EQUALS, 0, 1, SelectionForm.BITMASK, 0, 26.5, 10.3, "8, 15"),
        new Measured(Operation.EQUALS, 0, 1, SelectionForm.BITMASK, 1, 21.7, 4.6, "8, 15"),
        new Measured(Operation.EQUALS, 0, 1, SelectionForm.INDEXED, 0, 25.8, 10.5, "8, 15"),
        new Measured(Operation.EQUALS, 0, 1, SelectionForm.INDEXED, 1, 22.2, 6.2, "8, 15"),
        new Measured(
            Operation.EQUALS, 1, 2, SelectionForm.ALL, 0, 32.3, 17.1, "16, 20, 32, 40, 63"),
        new Measured(Operation.EQUALS, 1, 2, SelectionForm.ALL, 1, 35.0, 6.6, "16, 20, 32, 40, 63"),
        new Measured(
            Operation.EQUALS, 1, 2, SelectionForm.BITMASK, 0, 46.2, 17.5, "16, 20, 32, 40, 63"),
        new Measured(
            Operation.EQUALS, 1, 2, SelectionForm.BITMASK, 1, 27.9, 9.1, "16, 20, 32, 40, 63"),
        new Measured(
            Operation.EQUALS, 1, 2, SelectionForm.INDEXED, 0, 40.7, -1.6, "16, 20, 32, 40, 63"),
        new Measured(
            Operation.EQUALS, 1, 2, SelectionForm.INDEXED, 1, 36.8, 10.4, "16, 20, 32, 40, 63"),
        new Measured(Operation.EQUALS, 2, 2, SelectionForm.ALL, 0, 43.8, 18.7, "64, 100, 128"),
        new Measured(Operation.EQUALS, 2, 2, SelectionForm.ALL, 1, 25.7, 12.2, "64, 100, 128"),
        new Measured(Operation.EQUALS, 2, 2, SelectionForm.BITMASK, 0, 42.2, 14.1, "64, 100, 128"),
        new Measured(Operation.EQUALS, 2, 2, SelectionForm.BITMASK, 1, 29.7, 25.0, "64, 100, 128"),
        new Measured(Operation.EQUALS, 2, 2, SelectionForm.INDEXED, 0, 31.0, 18.7, "64, 100, 128"),
        new Measured(Operation.EQUALS, 2, 2, SelectionForm.INDEXED, 1, 28.5, 22.3, "64, 100, 128"),
        new Measured(
            Operation.CONTAINS, 0, 1, SelectionForm.ALL, 0, -5.1, -48.9, "8:3, 15:3, 15:8"),
        new Measured(
            Operation.CONTAINS, 0, 1, SelectionForm.ALL, 1, -5.9, -21.6, "8:3, 15:3, 15:8"),
        new Measured(
            Operation.CONTAINS, 0, 1, SelectionForm.BITMASK, 0, -10.7, -40.5, "8:3, 15:3, 15:8"),
        new Measured(
            Operation.CONTAINS, 0, 1, SelectionForm.BITMASK, 1, -11.1, -17.8, "8:3, 15:3, 15:8"),
        new Measured(
            Operation.CONTAINS, 0, 1, SelectionForm.INDEXED, 0, -11.8, -46.5, "8:3, 15:3, 15:8"),
        new Measured(
            Operation.CONTAINS, 0, 1, SelectionForm.INDEXED, 1, -10.2, -20.5, "8:3, 15:3, 15:8"),
        new Measured(
            Operation.CONTAINS, 1, 1, SelectionForm.ALL, 0, 26.4, -0.7, "16:3, 32:3, 32:12, 63:3"),
        new Measured(
            Operation.CONTAINS, 1, 1, SelectionForm.ALL, 1, 26.4, 1.9, "16:3, 32:3, 32:12, 63:3"),
        new Measured(
            Operation.CONTAINS,
            1,
            1,
            SelectionForm.BITMASK,
            0,
            12.8,
            -3.4,
            "16:3, 32:3, 32:12, 63:3"),
        new Measured(
            Operation.CONTAINS,
            1,
            1,
            SelectionForm.BITMASK,
            1,
            11.0,
            2.7,
            "16:3, 32:3, 32:12, 63:3"),
        new Measured(
            Operation.CONTAINS,
            1,
            1,
            SelectionForm.INDEXED,
            0,
            16.7,
            -4.6,
            "16:3, 32:3, 32:12, 63:3"),
        new Measured(
            Operation.CONTAINS,
            1,
            1,
            SelectionForm.INDEXED,
            1,
            12.5,
            -1.2,
            "16:3, 32:3, 32:12, 63:3"),
        new Measured(Operation.CONTAINS, 1, 2, SelectionForm.ALL, 0, 31.5, 13.8, "32:20, 63:20"),
        new Measured(Operation.CONTAINS, 1, 2, SelectionForm.ALL, 1, 30.7, 12.9, "32:20, 63:20"),
        new Measured(Operation.CONTAINS, 1, 2, SelectionForm.BITMASK, 0, 26.1, 7.0, "32:20, 63:20"),
        new Measured(Operation.CONTAINS, 1, 2, SelectionForm.BITMASK, 1, 23.7, 5.7, "32:20, 63:20"),
        new Measured(Operation.CONTAINS, 1, 2, SelectionForm.INDEXED, 0, 25.4, 7.3, "32:20, 63:20"),
        new Measured(Operation.CONTAINS, 1, 2, SelectionForm.INDEXED, 1, 24.0, 5.7, "32:20, 63:20"),
        new Measured(
            Operation.CONTAINS, 2, 1, SelectionForm.ALL, 0, 77.0, 76.6, "64:3, 128:3, 128:12"),
        new Measured(
            Operation.CONTAINS, 2, 1, SelectionForm.ALL, 1, 77.0, 73.8, "64:3, 128:3, 128:12"),
        new Measured(
            Operation.CONTAINS, 2, 1, SelectionForm.BITMASK, 0, 74.8, 68.0, "64:3, 128:3, 128:12"),
        new Measured(
            Operation.CONTAINS, 2, 1, SelectionForm.BITMASK, 1, 73.4, 62.7, "64:3, 128:3, 128:12"),
        new Measured(
            Operation.CONTAINS, 2, 1, SelectionForm.INDEXED, 0, 76.0, 73.8, "64:3, 128:3, 128:12"),
        new Measured(
            Operation.CONTAINS, 2, 1, SelectionForm.INDEXED, 1, 72.7, 67.0, "64:3, 128:3, 128:12"),
        new Measured(
            Operation.CONTAINS, 2, 2, SelectionForm.ALL, 0, 69.1, 68.9, "64:20, 128:20, 128:40"),
        new Measured(
            Operation.CONTAINS, 2, 2, SelectionForm.ALL, 1, 67.8, 67.2, "64:20, 128:20, 128:40"),
        new Measured(
            Operation.CONTAINS,
            2,
            2,
            SelectionForm.BITMASK,
            0,
            73.5,
            60.2,
            "64:20, 128:20, 128:40"),
        new Measured(
            Operation.CONTAINS,
            2,
            2,
            SelectionForm.BITMASK,
            1,
            71.3,
            57.0,
            "64:20, 128:20, 128:40"),
        new Measured(
            Operation.CONTAINS,
            2,
            2,
            SelectionForm.INDEXED,
            0,
            72.9,
            64.2,
            "64:20, 128:20, 128:40"),
        new Measured(
            Operation.CONTAINS,
            2,
            2,
            SelectionForm.INDEXED,
            1,
            71.3,
            55.5,
            "64:20, 128:20, 128:40"));
  }

  private static final String GRID_ID = "grid-20261119";

  private static List<MatrixRow> conservativeMatrix() {
    ArrayList<MatrixRow> rows = new ArrayList<>();
    List<Measured> measurements = gridMeasurements();
    int[][] haystackBuckets = {{0, 15}, {16, 63}, {64, Integer.MAX_VALUE}};
    int[][] needleBuckets = {{0, 0}, {1, 15}, {16, Integer.MAX_VALUE}};
    int[][] nullBuckets = {{0, 0}, {1, 100}};
    for (Operation operation : Operation.values()) {
      for (int haystack = 0; haystack < haystackBuckets.length; haystack++) {
        for (int needle = 0; needle < needleBuckets.length; needle++) {
          for (SelectionForm selection :
              List.of(SelectionForm.ALL, SelectionForm.BITMASK, SelectionForm.INDEXED)) {
            for (int nulls = 0; nulls < nullBuckets.length; nulls++) {
              int minimumSelected = selection == SelectionForm.ALL ? 100 : 0;
              Measured measured = null;
              for (Measured candidate : measurements) {
                if (candidate.operation() == operation
                    && candidate.haystackBucket() == haystack
                    && candidate.needleBucket() == needle
                    && candidate.form() == selection
                    && candidate.nullBucket() == nulls) {
                  measured = candidate;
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
                      + (measured == null ? "unmeasured" : GRID_ID);
              rows.add(
                  new MatrixRow(
                      operation,
                      haystackBuckets[haystack][0],
                      haystackBuckets[haystack][1],
                      needleBuckets[needle][0],
                      needleBuckets[needle][1],
                      selection,
                      minimumSelected,
                      100,
                      nullBuckets[nulls][0],
                      nullBuckets[nulls][1],
                      measured == null ? 0.0 : measured.medianImprovement(),
                      MINIMUM_MARGIN_PERCENT,
                      measured == null ? Path.SCALAR : measured.path(),
                      id,
                      measured == null ? unmeasuredReason(operation, needle) : measured.note()));
            }
          }
        }
      }
    }
    return List.copyOf(rows);
  }

  /** Why the grid has no length in a bucket (design D2). */
  private static String unmeasuredReason(Operation operation, int needleBucket) {
    if (needleBucket == 0) {
      return "not measured: an empty needle reads no bytes";
    }
    return operation == Operation.EQUALS
        ? "not measured: the needle's length lies outside the haystack bucket, so most rows differ"
            + " in length and return before reading bytes"
        : "not measured: the needle is longer than the bucket's values";
  }
}
