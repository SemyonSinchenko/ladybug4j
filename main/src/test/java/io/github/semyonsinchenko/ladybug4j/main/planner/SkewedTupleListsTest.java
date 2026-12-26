package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Long lists of an accumulated tuple scan cut across workers (pipeline runtime spec "Small
 * expanding sources split their morsels"): LSQB q3's shape over 12 countries, one of which owns
 * most of the 300 cities, accumulates (country, cities) tuples whose scan feeds a hash-join probe;
 * the long city list goes out in list slices, one morsel each, and the count equals one worker's.
 */
@Timeout(300)
class SkewedTupleListsTest {

  private static final int COUNTRIES = 12;
  private static final int CITIES = 300;
  private static final int PERSONS = 2_000;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  static final String Q3 =
      "MATCH (country:Country)"
          + " MATCH (person1:Person)-[:IsLocatedIn]->(city1:City)-[:IsPartOf]->(country)"
          + " MATCH (person2:Person)-[:IsLocatedIn]->(city2:City)-[:IsPartOf]->(country)"
          + " MATCH (person3:Person)-[:IsLocatedIn]->(city3:City)-[:IsPartOf]->(country)"
          + " MATCH (person1)-[:Knows]->(person2)-[:Knows]->(person3)-[:Knows]->(person1)"
          + " RETURN count(*) AS count";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Country", "id", property("id", LogicalTypeId.INT64))
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .rel("IsPartOf", "City", "Country")
            .rel("IsLocatedIn", "Person", "City")
            .rel("Knows", "Person", "Person");
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Country", "id", ids(COUNTRIES))
            .column("City", "id", ids(CITIES))
            .column("Person", "id", ids(PERSONS));
    for (int city = 0; city < CITIES; city++) {
      // Country 0 owns 200 cities, the others about nine each.
      tables.edge("IsPartOf", city, city < 200 ? 0 : 1 + city % (COUNTRIES - 1));
    }
    for (int person = 0; person < PERSONS; person++) {
      tables.edge("IsLocatedIn", person, (person * 7L) % CITIES);
      for (int k = 1; k <= 6; k++) {
        tables.edge("Knows", person, (person + k * 13L) % PERSONS);
        tables.edge("Knows", person, (person * 3L + k) % PERSONS);
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static Object[] ids(int count) {
    Object[] ids = new Object[count];
    for (int i = 0; i < count; i++) {
      ids[i] = (long) i;
    }
    return ids;
  }

  private static InMemoryQueries.Outcome run(int threads) {
    return InMemoryQueries.execute(
        STORAGE,
        STATISTICS,
        Q3,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults(),
        PassSequence.nativeOrder());
  }

  /**
   * The morsels of tuple scans that feed an expanding operator, and the tuples their tables hold
   * (rows the scan emits per tuple are not counted).
   */
  private static long[] tupleScanMorsels(InMemoryQueries.Outcome outcome) {
    long morsels = 0;
    long sources = 0;
    for (Pipeline pipeline : outcome.plan().pipelines()) {
      PhysicalOperator source = pipeline.operators().getFirst();
      if (source.type() == PhysicalOperatorType.TABLE_FUNCTION_CALL
          && source.describe().contains("accumulated table")
          && pipeline.expands()) {
        morsels += outcome.profile().get(QueryProfile.Metric.MORSELS, source.id());
        sources++;
      }
    }
    return new long[] {morsels, sources};
  }

  @Test
  void aLongCityListIsCutAcrossWorkersAndTheCountStays() {
    InMemoryQueries.Outcome serial = run(1);
    long count = (Long) serial.rows().getFirst().getFirst();
    assertTrue(count > 0, "the triangles exist");
    long[] serialMorsels = tupleScanMorsels(serial);
    assertTrue(serialMorsels[1] > 0, "an expanding pipeline reads an accumulated tuple table");
    for (int threads : new int[] {2, 4, 8}) {
      InMemoryQueries.Outcome parallel = run(threads);
      assertEquals(serial.rows(), parallel.rows(), "" + threads);
      // At most four pieces per worker of tuples, plus the list slices of the long city list.
      long[] morsels = tupleScanMorsels(parallel);
      assertTrue(
          morsels[0] > Math.min(COUNTRIES, 4L * threads) * morsels[1],
          threads + " workers: " + morsels[0] + " morsels over " + morsels[1] + " scans");
    }
  }
}
