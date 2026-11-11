package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import java.nio.file.Path;
import java.time.Duration;

/** Fixture databases and budget pressure for tests outside this package. */
public final class TestDatabases {

  private TestDatabases() {}

  /** The committed benchmark-small fixture: Person, Organisation, Place, Tag, and their edges. */
  public static Path benchmark() {
    return ReadOnlyApiTest.benchmarkDatabase();
  }

  /** The committed CSR fixture whose {@code bulk} node table has 131 080 rows. */
  public static Path bulk() {
    return ReadOnlyApiTest.bulkDatabase();
  }

  /**
   * The committed exact-numeric fixture; node table {@code N} has the UINT128 column {@code u_mix}.
   */
  public static Path exactNumeric() {
    return ReadOnlyApiTest.exactNumericDatabase();
  }

  /** Options with {@code threads} workers, a {@code budget}, and a {@code memoryWait}. */
  public static DatabaseOptions options(int threads, long budget, Duration memoryWait) {
    return DatabaseOptions.defaults()
        .withExecution(new ExecutionOptions(threads, Duration.ofMinutes(2), Duration.ofSeconds(30)))
        .withMemoryBudgetBytes(budget)
        .withMemoryWaitTimeout(memoryWait);
  }

  /** Fills the free budget of {@code database} with an {@code EXECUTION} holder. */
  public static MemoryManager.Holder fillBudget(Database database, long leaveFree) {
    MemoryManager memory = database.memory();
    MemoryManager.Holder hog = memory.createHolder("hog", MemoryPool.EXECUTION);
    memory.reserve(hog, memory.budgetBytes() - memory.totalBytes() - leaveFree);
    return hog;
  }

  /** Releases and closes a holder from {@link #fillBudget}. */
  public static void release(Database database, MemoryManager.Holder hog) {
    database.memory().release(hog, hog.bytes());
    hog.close();
  }

  /** The page cache of {@code database}, for tests outside this package that hook its loads. */
  public static io.github.semyonsinchenko.ladybug4j.storage.BufferManager pageCache(
      Database database) {
    return database.pageCache();
  }
}
