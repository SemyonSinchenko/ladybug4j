package io.github.semyonsinchenko.ladybug4j.common.support;

/**
 * The single stable error type for every unsupported public path. It always names the exact
 * unsupported contract and its stable diagnostic identifier so {@code EXPLAIN} output, CLI errors,
 * and compatibility reports can cite the same metadata as the support registry.
 */
public class UnsupportedFeatureException extends RuntimeException {

  private final String diagnosticId;
  private final String contract;

  public UnsupportedFeatureException(SupportEntry entry) {
    this(entry, null);
  }

  public UnsupportedFeatureException(SupportEntry entry, String detail) {
    super(
        "unsupported feature: "
            + entry.area()
            + "."
            + entry.contract()
            + " ("
            + entry.diagnosticId()
            + ")"
            + (detail == null ? "" : ": " + detail));
    this.diagnosticId = entry.diagnosticId();
    this.contract = entry.contract();
  }

  /** The stable diagnostic identifier of the unsupported contract. */
  public String diagnosticId() {
    return diagnosticId;
  }

  /** The simple name of the unsupported contract. */
  public String contract() {
    return contract;
  }
}
