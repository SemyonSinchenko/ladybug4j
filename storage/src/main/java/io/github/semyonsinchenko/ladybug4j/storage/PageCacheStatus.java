package io.github.semyonsinchenko.ladybug4j.storage;

/**
 * A diagnostic snapshot of a {@link BufferManager}. Counters are read without a lock while pins
 * proceed, so the fields agree with each other only at quiescent points.
 *
 * @param blocks frame blocks currently allocated
 * @param frames frames in those blocks
 * @param residentFrames frames holding a resident page
 * @param pinnedFrames frames whose page has at least one pin, including frames being loaded
 * @param outstandingPins pins summed over every page
 * @param highWaterFrames the most frames ever in use at once
 * @param loads pages read from the file
 * @param missEvictions resident pages evicted by the clock to serve a miss
 * @param budgetEvictions resident pages evicted for the memory budget
 */
public record PageCacheStatus(
    int blocks,
    long frames,
    long residentFrames,
    long pinnedFrames,
    long outstandingPins,
    int highWaterFrames,
    long loads,
    long missEvictions,
    long budgetEvictions) {}
