package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableConsumer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The runs of an operator's finished consumers after a pass of a spilled join (change 140, design
 * D4): one consumer without open state, so a pipeline run once per pass registers its workers'
 * consumers next to one archive instead of next to every earlier pass's consumers, whose fair
 * shares would shrink each pass's grants.
 *
 * <p>Threading: runs are added by the coordinating thread between passes; any thread may spill
 * them; readers find them through the operator's consumers like any other run. The finished
 * consumers keep counting their runs' resident bytes, which this consumer sums.
 */
final class ArchiveConsumer extends SpillableConsumer {

  private final List<SpillableConsumer> finished = new CopyOnWriteArrayList<>();

  ArchiveConsumer(String name) {
    super(name);
  }

  /** Counts {@code consumer}'s runs, which moved here; it has no open state. */
  void adopt(SpillableConsumer consumer) {
    finished.add(consumer);
  }

  /** The resident bytes of the archived runs, as their finished consumers count them. */
  @Override
  public long bytes() {
    long total = 0;
    for (SpillableConsumer consumer : finished) {
      total += consumer.bytes();
    }
    return total;
  }

  @Override
  public long openBytes() {
    return 0;
  }

  @Override
  public long batchGrowthBytes() {
    return 0;
  }

  @Override
  protected void seal() {}
}
