package io.github.semyonsinchenko.ladybug4j.main.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The seeded benchmark dataset: deterministic per seed, and each parameter does what it says. */
class BenchmarkDataTest {

  private static long single(InMemoryStorage storage, String cypher) {
    List<List<Object>> rows =
        InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), cypher);
    assertEquals(1, rows.size(), cypher);
    return (Long) rows.getFirst().getFirst();
  }

  private static String fingerprint(InMemoryTables tables) {
    StringBuilder text = new StringBuilder();
    for (int row = 0; row < 250; row += 7) {
      text.append(tables.value("Person", "firstName", row))
          .append(tables.value("Person", "birthday", row))
          .append(tables.value("Person", "creationDate", row))
          .append(';');
    }
    return text.toString();
  }

  @Test
  void equalSeedsGiveEqualRowsAndOtherSeedsDiffer() {
    String first = fingerprint(BenchmarkData.builder().tables());
    assertEquals(first, fingerprint(BenchmarkData.builder().tables()));
    assertNotEquals(first, fingerprint(BenchmarkData.builder().seed(7).tables()));
    InMemoryStorage a = BenchmarkData.standard();
    InMemoryStorage b = BenchmarkData.standard();
    String edges = "MATCH (a:Person)-[:knows]->(b:Person) RETURN count(b.ID)";
    assertEquals(single(a, edges), single(b, edges));
  }

  @Test
  void tablesHaveTheFixtureShape() {
    InMemoryStorage storage = BenchmarkData.standard();
    assertEquals(250, single(storage, "MATCH (p:Person) RETURN count(*)"));
    assertEquals(400, single(storage, "MATCH (c:Comment) RETURN count(*)"));
    assertEquals(
        1_000_249L, single(storage, "MATCH (p:Person) RETURN max(p.ID)"), "IDs are base + offset");
    // Every comment has exactly one creator and is a reply to a post or to a comment.
    assertEquals(
        400,
        single(storage, "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN count(p.ID)"));
    assertEquals(
        400,
        single(storage, "MATCH (c:Comment)-[:replyOfPost]->(p:Post) RETURN count(p.ID)")
            + single(
                storage, "MATCH (c:Comment)-[:replyOfComment]->(d:Comment) RETURN count(d.ID)"));
  }

  @Test
  void scaleMultipliesNodeRows() {
    InMemoryStorage storage = BenchmarkData.builder().scale(3).storage();
    assertEquals(750, single(storage, "MATCH (p:Person) RETURN count(*)"));
    assertEquals(1200, single(storage, "MATCH (c:Comment) RETURN count(*)"));
  }

  @Test
  void nullSharesBoundTheNullValues() {
    InMemoryStorage none = BenchmarkData.builder().nullShares(0, 0, 0).storage();
    assertEquals(0, single(none, "MATCH (p:Person) WHERE p.birthday IS NULL RETURN count(*)"));
    assertEquals(0, single(none, "MATCH (c:Comment) WHERE c.length IS NULL RETURN count(*)"));
    InMemoryStorage all = BenchmarkData.builder().nullShares(1, 1, 1).storage();
    assertEquals(250, single(all, "MATCH (p:Person) WHERE p.birthday IS NULL RETURN count(*)"));
    assertEquals(400, single(all, "MATCH (c:Comment) WHERE c.content IS NULL RETURN count(*)"));
  }

  @Test
  void hubsHaveTheirDegree() {
    InMemoryStorage storage = BenchmarkData.builder().knowsHub(11, 1000).storage();
    long hub =
        single(
            storage, "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID = 1000011 RETURN count(*)");
    // 1000 draws over 250 people, heavy-headed, without the hub itself.
    assertTrue(hub > 100 && hub < 250, "hub degree " + hub);
    long other =
        single(
            storage, "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID = 1000007 RETURN count(*)");
    assertTrue(other <= 8, "non-hub degree " + other);
    long members =
        single(
            BenchmarkData.builder().memberHub(5, 2000).storage(),
            "MATCH (f:Forum)-[:hasMember]->(p:Person) WHERE f.ID = 4000005 RETURN count(*)");
    assertTrue(members > 150, "member hub degree " + members);
  }

  @Test
  void timestampsStayInTheirSpan() {
    InMemoryStorage storage = BenchmarkData.builder().timestampSpanSeconds(86_400).storage();
    assertEquals(
        0,
        single(
            storage,
            "MATCH (p:Person) WHERE p.creationDate >= timestamp('2010-01-02 00:00:00')"
                + " OR p.creationDate < timestamp('2010-01-01 00:00:00') RETURN count(*)"));
  }
}
