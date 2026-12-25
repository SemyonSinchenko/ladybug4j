package io.github.semyonsinchenko.ladybug4j.common.spill;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SpillableConsumerCheckTest {

  /** A consumer that counts its measurements and seals; its bytes are set by the test. */
  private static final class Counting extends SpillableConsumer {
    long held;
    int measurements;
    int boundaries;
    int seals;

    Counting() {
      super("counting");
    }

    @Override
    public long bytes() {
      measurements++;
      return held;
    }

    @Override
    public long openBytes() {
      return held;
    }

    @Override
    public long batchGrowthBytes() {
      return 10;
    }

    @Override
    protected int rowsPerCheck() {
      return 100;
    }

    @Override
    protected void seal() {
      seals++;
    }

    @Override
    protected void atBatchBoundary() {
      boundaries++;
    }
  }

  private static Counting within() {
    Counting consumer = new Counting();
    consumer.assign(1_000, 1_000);
    consumer.held = 100;
    return consumer;
  }

  @Test
  void smallBatchesMeasureOncePerCoveredRows() {
    Counting consumer = within();
    for (int batch = 0; batch < 10; batch++) {
      consumer.checkGrant(10);
    }
    assertEquals(1, consumer.measurements, "the first batch measures, nine more fit its rows");
    consumer.checkGrant(1);
    assertEquals(2, consumer.measurements, "the 101st row passes the covered rows");
  }

  @Test
  void everyMeasurementStartsAtTheBatchBoundaryHook() {
    Counting consumer = within();
    for (int batch = 0; batch < 25; batch++) {
      consumer.checkGrant(10);
    }
    consumer.checkGrant();
    assertEquals(
        4, consumer.boundaries, "three covered runs of 100 rows, then the unamortized check");
    assertEquals(consumer.measurements, consumer.boundaries);
  }

  @Test
  void aChangedGrantOrFairShareMeasuresAgain() {
    Counting consumer = within();
    consumer.checkGrant(1);
    consumer.raiseGrant(2_000);
    consumer.checkGrant(1);
    assertEquals(2, consumer.measurements);
    consumer.assign(800, 2_000);
    consumer.checkGrant(1);
    assertEquals(3, consumer.measurements);
  }

  @Test
  void aSealRequestIsServedAtTheNextBatch() {
    Counting consumer = within();
    consumer.checkGrant(1);
    consumer.requestSeal();
    consumer.checkGrant(1);
    assertEquals(1, consumer.seals);
  }

  @Test
  void aConsumerOverItsGrantMeasuresEveryBatch() {
    Counting consumer = within();
    consumer.held = 2_000;
    consumer.checkGrant(1);
    int afterFirst = consumer.measurements;
    consumer.checkGrant(1);
    assertEquals(true, consumer.measurements > afterFirst, "no measurement was skipped over");
  }

  @Test
  void theUnamortizedCheckMeasuresEveryBatch() {
    Counting consumer = within();
    consumer.checkGrant();
    consumer.checkGrant();
    assertEquals(2, consumer.measurements);
  }
}
