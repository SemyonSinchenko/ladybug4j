package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Submission times of worker jobs, for the queue wait the task-worker event reports. Kept apart
 * from {@link TaskWorkerEvent} so that a launch without {@code jdk.jfr} never loads an event class.
 */
final class QueueTiming {
  /** The submission time a job carries while the task-worker event is disabled. */
  static final long UNTIMED = Long.MIN_VALUE;

  private QueueTiming() {}

  /** The submission time of a job: {@link System#nanoTime()} if {@code timed}. */
  static long submissionTime(boolean timed) {
    return timed ? System.nanoTime() : UNTIMED;
  }

  /** The queue wait of a job submitted at {@code submitted} that started at {@code started}. */
  static long queuedSince(long submitted, long started) {
    return submitted == UNTIMED ? 0 : started - submitted;
  }
}
