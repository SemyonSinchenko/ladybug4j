package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.StageProfileTest.digest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.processor.PathChoice;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Reading, merging and writing a database's stage profile in its work directory. */
@Timeout(60)
class StageProfileStoreTest {

  private static final Instant DAY_0 = Instant.parse("2026-12-30T12:00:00Z");

  @TempDir Path root;

  private static Clock day(int offset) {
    return Clock.fixed(DAY_0.plusSeconds(86_400L * offset), ZoneOffset.UTC);
  }

  private static StageProfile.Entry used(int key, long nanos, int generated, int interpreted) {
    return new StageProfile.Entry(digest(key), nanos, generated, interpreted, 0);
  }

  @Test
  void aWrittenProfileIsTheNextProcessPrior() {
    StageProfileStore first = StageProfileStore.open(root, day(0));
    assertNull(first.prior(digest(1)));
    first.save(List.of(used(1, 500_000_000L, 7, 2)));
    assertEquals(1, first.saves());
    assertTrue(Files.isRegularFile(root.resolve(StageProfileStore.scope()).resolve("profile")));

    StageProfileStore next = StageProfileStore.open(root, day(0));
    StageProfile.Entry prior = next.prior(digest(1));
    assertNotNull(prior);
    assertEquals(500_000_000L, next.decayedNanos(prior));
    assertEquals(7, prior.generatedWins());
    assertEquals(2, prior.interpretedWins());
    assertEquals(0, next.rejected());
  }

  @Test
  void theInterpretedTimeHalvesPerDaySinceItsLastUse() {
    StageProfileStore.open(root, day(0)).save(List.of(used(1, 800, 0, 0)));
    StageProfileStore later = StageProfileStore.open(root, day(3));
    assertEquals(100, later.decayedNanos(later.prior(digest(1))));
  }

  @Test
  void aMergeKeepsTheLargerTimeAndAddsWinsSinceTheLastWrite() {
    StageProfileStore a = StageProfileStore.open(root, day(0));
    StageProfileStore b = StageProfileStore.open(root, day(0));
    a.save(List.of(used(1, 300, 2, 1), used(2, 50, 0, 0)));
    b.save(List.of(used(1, 200, 3, 0)));
    StageProfileStore next = StageProfileStore.open(root, day(1));
    StageProfile.Entry one = next.prior(digest(1));
    assertEquals(300, one.interpretedNanos());
    assertEquals(5, one.generatedWins());
    assertEquals(1, one.interpretedWins());
    assertNotNull(next.prior(digest(2)), "a key only the other process used is kept");
  }

  @Test
  void theMostRecentlyUsedKeysAreKeptWithinTheBound() {
    List<StageProfile.Entry> old = new ArrayList<>();
    for (int key = 0; key < StageProfile.MAX_RECORDS; key++) {
      old.add(used(key, 1, 0, 0));
    }
    StageProfileStore.open(root, day(0)).save(old);
    StageProfileStore.open(root, day(1)).save(List.of(used(-1, 1, 0, 0)));
    StageProfileStore next = StageProfileStore.open(root, day(1));
    assertNotNull(next.prior(digest(-1)), "the key used last is kept");
    int kept = 0;
    for (int key = 0; key < StageProfile.MAX_RECORDS; key++) {
      kept += next.prior(digest(key)) == null ? 0 : 1;
    }
    assertEquals(StageProfile.MAX_RECORDS - 1, kept);
  }

  @Test
  void anInvalidProfileIsIgnoredAndCountedAndThenReplaced() throws Exception {
    Path file = root.resolve(StageProfileStore.scope()).resolve("profile");
    Files.createDirectories(file.getParent());
    Files.write(file, new byte[] {1, 2, 3});
    StageProfileStore store = StageProfileStore.open(root, day(0));
    assertEquals(1, store.rejected());
    assertNull(store.prior(digest(1)));
    store.save(List.of(used(1, 10, 0, 0)));
    assertNotNull(StageProfileStore.open(root, day(0)).prior(digest(1)));
  }

  @Test
  void aForeignScopeIsNotReadAndOnlyTheNewestScopesAreKept() throws Exception {
    List<Path> foreign = new ArrayList<>();
    for (int i = 0; i < StageProfileStore.MAX_SCOPES + 2; i++) {
      Path scope = root.resolve(String.format("%016x", i + 1));
      Files.createDirectories(scope);
      Files.write(
          scope.resolve("profile"),
          StageProfile.encode(List.of(new StageProfile.Entry(digest(1), 9, 0, 0, 20_000))));
      Files.setLastModifiedTime(scope, FileTime.from(DAY_0.minusSeconds(1_000L * (20 - i))));
      foreign.add(scope);
    }
    Path unrelated = root.resolve("notes");
    Files.createDirectories(unrelated);

    StageProfileStore store = StageProfileStore.open(root, day(0));
    assertNull(store.prior(digest(1)), "another scope's profile is not read");
    int kept = 0;
    for (Path scope : foreign) {
      kept += Files.exists(scope) ? 1 : 0;
    }
    // The current scope is one of the kept ones, so the newest others fill the rest.
    assertEquals(StageProfileStore.MAX_SCOPES - 1, kept);
    assertFalse(Files.exists(foreign.getFirst()), "the oldest scope is removed");
    assertTrue(Files.exists(foreign.getLast()), "the newest scope is kept");
    assertTrue(Files.isDirectory(unrelated), "a directory that is no scope is left alone");
  }

  @Test
  void concurrentWritersAlwaysLeaveAValidProfile() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> writers = new ArrayList<>();
      for (int writer = 0; writer < 2; writer++) {
        int base = writer * 100;
        writers.add(
            pool.submit(
                () -> {
                  StageProfileStore store = StageProfileStore.open(root, day(0));
                  for (int round = 0; round < 50; round++) {
                    store.save(List.of(used(base + round % 10, round, 1, 0)));
                    StageProfileStore reader = StageProfileStore.open(root, day(0));
                    assertEquals(0, reader.rejected(), "a reader never sees a partial file");
                  }
                }));
      }
      for (Future<?> writer : writers) {
        writer.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    try (var files = Files.list(root.resolve(StageProfileStore.scope()))) {
      assertEquals(List.of("profile"), files.map(f -> f.getFileName().toString()).toList());
    }
  }

  @Test
  void withoutAWorkDirectoryNothingIsWritten() {
    StageProfileStore store = StageProfileStore.open(null, day(0));
    assertFalse(store.due());
    store.save(List.of(used(1, 10, 0, 0)));
    assertEquals(0, store.saves());
  }

  @Test
  void aKeyThatReachedTheBudgetStartsAtItsPriorAndPrefersItsMoreFrequentPath() {
    StageCacheKey key = new StageCacheKey("stage text", "stage text".hashCode());
    StageProfileStore.open(root, day(0))
        .save(
            List.of(
                new StageProfile.Entry(key.digest(), 400_000_000L, 1, 5, 0),
                new StageProfile.Entry(new StageCacheKey("other", 1).digest(), 1_000L, 0, 0, 0)));
    StageDemand demand = new StageDemand(16, StageProfileStore.open(root, day(1)));
    StageDemand.Record record = demand.of(key);
    assertEquals(200_000_000L, record.nanos(), "halved for the day since its last use");
    assertEquals(PathChoice.INTERPRETED, record.startPath());
    PathChoice choice = record.newChoice();
    assertTrue(choice.preferred(PathChoice.INTERPRETED));
    // Each morsel end with both paths measured counts for the path then preferred.
    choice.add(PathChoice.INTERPRETED, 100, 1);
    choice.add(PathChoice.GENERATED, 50, 1);
    choice.endMorsel();
    assertTrue(choice.preferred(PathChoice.GENERATED));
    demand.save();
    StageProfile.Entry written = StageProfileStore.open(root, day(1)).prior(key.digest());
    assertEquals(2, written.generatedWins(), "one win added to the prior's one");
    assertEquals(5, written.interpretedWins());
    assertEquals(200_000_000L, written.interpretedNanos());
    assertEquals(PathChoice.GENERATED, demand.of(new StageCacheKey("new", 2)).startPath());
  }
}
