package io.github.semyonsinchenko.ladybug4j.main.client;

/**
 * Where an exported stream's batches come from: the live result of a running query, or the fixed
 * batch of a session table. A real boundary with those two implementations; the reader drives both
 * the same way.
 *
 * <p>Threading: {@link #next} runs on the thread serving the consumer's batch request, one at a
 * time; {@link #release} may run on an Arrow release callback thread and never waits.
 */
interface BatchSource {

  /**
   * The columns of the next batch, whose buffers {@code into} holds from now on, or {@code null} at
   * the end of the stream.
   *
   * @throws RuntimeException the failure of the source, such as the query's first failure
   */
  ResultStreamReader.Table next(ExportedResult.Batch into);

  /** Lets go of the source: a running query is cancelled without waiting. Idempotent. */
  void release();
}
