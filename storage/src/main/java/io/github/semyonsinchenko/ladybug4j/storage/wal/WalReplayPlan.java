package io.github.semyonsinchenko.ladybug4j.storage.wal;

/**
 * Immutable descriptive metadata for the replay range of one inspected WAL: what native recovery
 * would consider, derived only from fully validated frames. The plan has no apply method, owns no
 * file resources, and never implies that any {@link WalReplayer} path will run - replay stays a
 * placeholder.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record WalReplayPlan(
    long replayBoundaryOffset,
    long lastCommitEndOffset,
    WalInspector.CheckpointStatus checkpointStatus,
    int validatedRecordCount,
    boolean endsInCheckpoint) {

  /** Builds the plan for one inspection report. */
  public static WalReplayPlan of(WalInspector.Report report) {
    int validatedRecordCount = 0;
    for (WalInspector.Entry entry : report.records()) {
      validatedRecordCount +=
          switch (entry.support()) {
            case DECODED, PARTIAL, OPAQUE -> 1;
            case UNSUPPORTED, FAILED -> 0;
          };
    }
    return new WalReplayPlan(
        report.replayBoundaryOffset(),
        report.lastCommitEndOffset(),
        report.checkpoint(),
        validatedRecordCount,
        report.checkpoint() == WalInspector.CheckpointStatus.FINAL);
  }
}
