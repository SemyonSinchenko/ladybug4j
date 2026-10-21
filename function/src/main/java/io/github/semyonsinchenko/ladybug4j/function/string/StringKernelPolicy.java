package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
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

  public record MachineFacts(String cpu, int jdkFeature, int vectorBits) {}

  public record Shape(
      Operation operation,
      int haystackLength,
      int needleLength,
      SelectionForm selectionForm,
      int selectedPercent,
      int nullPercent) {
    public Shape {
      if (operation == null || selectionForm == null) throw new IllegalArgumentException("shape");
      if (haystackLength < 0 || needleLength < 0)
        throw new IllegalArgumentException("negative length");
      if (selectedPercent < 0 || selectedPercent > 100 || nullPercent < 0 || nullPercent > 100) {
        throw new IllegalArgumentException("density must be in [0, 100]");
      }
    }
  }

  public record MatrixRow(
      Operation operation,
      int minimumHaystackLength,
      int maximumNeedleLength,
      int minimumSelectedPercent,
      int maximumNullPercent,
      double medianImprovementPercent,
      double requiredMarginPercent,
      Path path,
      String id) {}

  public record Decision(Path path, String reason, String matrixRow) {}

  public static final MachineFacts BASELINE =
      new MachineFacts(
          "x86-64 baseline (stage-01 host)", 25, AsciiVectorKernels.SPECIES.vectorBitSize());
  public static final int WARMUP_ITERATIONS = 5;
  public static final int SAMPLE_ITERATIONS = 10;
  public static final double MINIMUM_MARGIN_PERCENT = 10.0;

  private static final List<MatrixRow> CONSERVATIVE_MATRIX =
      List.of(
          new MatrixRow(
              Operation.EQUALS,
              0,
              Integer.MAX_VALUE,
              0,
              100,
              0.0,
              MINIMUM_MARGIN_PERCENT,
              Path.SCALAR,
              "equals-unmeasured-conservative"),
          new MatrixRow(
              Operation.CONTAINS,
              0,
              Integer.MAX_VALUE,
              0,
              100,
              0.0,
              MINIMUM_MARGIN_PERCENT,
              Path.SCALAR,
              "contains-unmeasured-conservative"));

  private final boolean scalarEverywhere;

  public StringKernelPolicy() {
    this(false);
  }

  private StringKernelPolicy(boolean scalarEverywhere) {
    this.scalarEverywhere = scalarEverywhere;
  }

  public static StringKernelPolicy scalarEverywhere() {
    return new StringKernelPolicy(true);
  }

  public Decision decide(
      Shape shape, StringEncodingFact haystackFact, StringEncodingFact needleFact) {
    if (shape.selectionForm() == SelectionForm.INDEXED) {
      return new Decision(Path.SCALAR, "INDEXED selection preserves scalar row order", "none");
    }
    if (!haystackFact.permitsAsciiFastPath() || !needleFact.permitsAsciiFastPath()) {
      return new Decision(Path.SCALAR, "operands are not confirmed ASCII", "none");
    }
    if (scalarEverywhere) return new Decision(Path.SCALAR, "scalar-everywhere policy", "none");
    for (MatrixRow row : CONSERVATIVE_MATRIX) {
      if (row.operation() == shape.operation()
          && shape.haystackLength() >= row.minimumHaystackLength()
          && shape.needleLength() <= row.maximumNeedleLength()
          && shape.selectedPercent() >= row.minimumSelectedPercent()
          && shape.nullPercent() <= row.maximumNullPercent()) {
        if (row.path() == Path.VECTOR
            && row.medianImprovementPercent() >= row.requiredMarginPercent()) {
          return new Decision(Path.VECTOR, "measured margin met", row.id());
        }
        return new Decision(Path.SCALAR, "measured margin did not meet the minimum", row.id());
      }
    }
    return new Decision(Path.SCALAR, "no measured matrix row met the minimum margin", "none");
  }

  public List<MatrixRow> matrix() {
    return CONSERVATIVE_MATRIX;
  }
}
