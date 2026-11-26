package io.github.semyonsinchenko.ladybug4j.main.testing;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeSet;

/**
 * A seeded, skewed in-memory dataset over {@link TestSchemas#benchmark()}, shaped like the native
 * {@code optimizer/benchmark-small-db} fixture ({@code tools/generate-optimizer-fixtures.py}): the
 * same tables, ID bases, value vocabularies, null shares, heavy-headed choices, and hubs, but its
 * own draws, so its rows are not the fixture's (change 146, design D5). Every property a test
 * relies on is a builder parameter: row counts scale with {@link #scale}, and the knows and
 * hasMember hubs, the null shares, and the timestamp spread are explicit.
 */
public final class BenchmarkData {

  /** Node row counts at scale 1, in the fixture generator's order. */
  public static final Map<String, Integer> NODE_COUNTS =
      Map.of(
          "Person", 250,
          "Comment", 400,
          "Post", 300,
          "Forum", 60,
          "Organisation", 50,
          "Place", 50,
          "Tag", 120,
          "Tagclass", 25);

  /** The {@code ID} of row 0 of each node table; row {@code i} has {@code base + i}. */
  public static final Map<String, Long> ID_BASE =
      Map.of(
          "Person", 1_000_000L,
          "Comment", 2_000_000L,
          "Post", 3_000_000L,
          "Forum", 4_000_000L,
          "Organisation", 5_000_000L,
          "Place", 6_000_000L,
          "Tag", 7_000_000L,
          "Tagclass", 8_000_000L);

  /** 2010-01-01T00:00:00Z in microseconds, the start of every timestamp. */
  public static final long EPOCH_MICROS = 1_262_304_000_000_000L;

  private static final String[] BROWSERS = {
    "Firefox", "Chrome", "Safari", "Opera", "InternetExplorer"
  };

  private long seed = 146;
  private int scale = 1;
  private long timestampSpanSeconds = 3L * 365 * 86_400;
  private double birthdayNullShare = 0.05;
  private double contentNullShare = 0.1;
  private double lengthNullShare = 0.05;
  private int knowsHub = 7;
  private int knowsHubDegree = 300;
  private int memberHub = 3;
  private int memberHubDegree = 400;

  /** A builder with the fixture generator's parameters at scale 1. */
  public static BenchmarkData builder() {
    return new BenchmarkData();
  }

  /** The dataset with every default parameter. */
  public static InMemoryStorage standard() {
    return builder().storage();
  }

  public BenchmarkData seed(long value) {
    seed = value;
    return this;
  }

  /** Multiplies every node row count; edge degrees stay per node, so edges grow linearly. */
  public BenchmarkData scale(int value) {
    if (value < 1) {
      throw new IllegalArgumentException("scale " + value);
    }
    scale = value;
    return this;
  }

  /** Every timestamp lies in {@code [EPOCH_MICROS, EPOCH_MICROS + seconds)}. */
  public BenchmarkData timestampSpanSeconds(long seconds) {
    if (seconds < 1) {
      throw new IllegalArgumentException("timestamp span " + seconds);
    }
    timestampSpanSeconds = seconds;
    return this;
  }

  /** The shares of null Person.birthday, Comment.content, and Comment.length values. */
  public BenchmarkData nullShares(double birthday, double content, double length) {
    birthdayNullShare = birthday;
    contentNullShare = content;
    lengthNullShare = length;
    return this;
  }

  /** The Person row whose knows list has {@code degree} draws instead of a random degree. */
  public BenchmarkData knowsHub(int person, int degree) {
    knowsHub = person;
    knowsHubDegree = degree;
    return this;
  }

  /** The Forum row whose hasMember list has {@code degree} draws instead of a random degree. */
  public BenchmarkData memberHub(int forum, int degree) {
    memberHub = forum;
    memberHubDegree = degree;
    return this;
  }

  /** The row count of {@code table} at this scale. */
  public int rows(String table) {
    return NODE_COUNTS.get(table) * scale;
  }

  /** Builds the tables; equal parameters give equal tables. */
  public InMemoryStorage storage() {
    return InMemoryStorage.of(tables());
  }

  /** Builds the tables without wrapping them in storage. */
  public InMemoryTables tables() {
    SplittableRandom random = new SplittableRandom(seed);
    InMemoryTables.Builder builder = InMemoryTables.builder(TestSchemas.benchmark());
    nodes(random, builder);
    edges(random, builder);
    return builder.build();
  }

  private void nodes(SplittableRandom random, InMemoryTables.Builder builder) {
    List<String> first = names("First%03d", 150);
    List<String> last = names("Last%03d", 400);
    List<String> addresses = new ArrayList<>();
    for (int i = 0; i < 500; i++) {
      addresses.add(
          random.nextInt(256)
              + "."
              + random.nextInt(256)
              + "."
              + random.nextInt(256)
              + "."
              + random.nextInt(256));
    }
    List<String> phrases = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      phrases.add("phrase " + i + " about topic " + (i % 37));
    }
    List<String> browsers = List.of(BROWSERS);
    List<String> languages = names("lang%d", 10);

    int people = rows("Person");
    Object[][] person = columns(8, people);
    for (int i = 0; i < people; i++) {
      person[0][i] = ID_BASE.get("Person") + i;
      person[1][i] = pick(random, first, 1.2);
      person[2][i] = pick(random, last, 2.0);
      person[3][i] = random.nextBoolean() ? "male" : "female";
      person[4][i] =
          maybe(
              random, birthdayNullShare, LocalDate.of(1960, 1, 1).plusDays(random.nextInt(16000)));
      person[5][i] = timestamp(random);
      person[6][i] = addresses.get(random.nextInt(addresses.size()));
      person[7][i] = pick(random, browsers, 1.2);
    }
    put(
        builder,
        "Person",
        person,
        "ID",
        "firstName",
        "lastName",
        "gender",
        "birthday",
        "creationDate",
        "locationIP",
        "browserUsed");

    int comments = rows("Comment");
    Object[][] comment = columns(6, comments);
    for (int i = 0; i < comments; i++) {
      comment[0][i] = ID_BASE.get("Comment") + i;
      comment[1][i] = timestamp(random);
      comment[2][i] = addresses.get(random.nextInt(addresses.size()));
      comment[3][i] = pick(random, browsers, 1.2);
      comment[4][i] = maybe(random, contentNullShare, pick(random, phrases, 1.2));
      comment[5][i] =
          maybe(random, lengthNullShare, (long) (2000 * Math.pow(random.nextDouble(), 3)));
    }
    put(
        builder,
        "Comment",
        comment,
        "ID",
        "creationDate",
        "locationIP",
        "browserUsed",
        "content",
        "length");

    int posts = rows("Post");
    Object[][] post = columns(8, posts);
    for (int i = 0; i < posts; i++) {
      post[0][i] = ID_BASE.get("Post") + i;
      post[1][i] = maybe(random, 0.8, "photo" + i + ".jpg");
      post[2][i] = timestamp(random);
      post[3][i] = addresses.get(random.nextInt(addresses.size()));
      post[4][i] = pick(random, browsers, 1.2);
      post[5][i] = pick(random, languages, 1.2);
      post[6][i] = maybe(random, 0.3, pick(random, phrases, 1.2));
      post[7][i] = (long) (3000 * Math.pow(random.nextDouble(), 2));
    }
    put(
        builder,
        "Post",
        post,
        "ID",
        "imageFile",
        "creationDate",
        "locationIP",
        "browserUsed",
        "language",
        "content",
        "length");

    int forums = rows("Forum");
    Object[][] forum = columns(3, forums);
    for (int i = 0; i < forums; i++) {
      forum[0][i] = ID_BASE.get("Forum") + i;
      forum[1][i] = "Forum title " + index(random, 200, 1.2);
      forum[2][i] = timestamp(random);
    }
    put(builder, "Forum", forum, "ID", "title", "creationDate");

    int organisations = rows("Organisation");
    Object[][] organisation = columns(4, organisations);
    List<String> kinds = List.of("company", "university", "school");
    for (int i = 0; i < organisations; i++) {
      organisation[0][i] = ID_BASE.get("Organisation") + i;
      organisation[1][i] = pick(random, kinds, 1.2);
      organisation[2][i] = "Org_" + i;
      organisation[3][i] = "http://org/" + i;
    }
    put(builder, "Organisation", organisation, "ID", "type", "name", "url");

    int places = rows("Place");
    Object[][] place = columns(4, places);
    for (int i = 0; i < places; i++) {
      place[0][i] = ID_BASE.get("Place") + i;
      place[1][i] = "Place_" + i;
      place[2][i] = "http://place/" + i;
      place[3][i] = i < 6 ? "continent" : i < 50 ? "country" : "city";
    }
    put(builder, "Place", place, "ID", "name", "url", "type");

    for (String table : List.of("Tag", "Tagclass")) {
      String prefix = table.equals("Tag") ? "Tag_" : "Class_";
      String url = table.equals("Tag") ? "http://tag/" : "http://class/";
      int count = rows(table);
      Object[][] values = columns(3, count);
      for (int i = 0; i < count; i++) {
        values[0][i] = ID_BASE.get(table) + i;
        values[1][i] = prefix + i;
        values[2][i] = url + i;
      }
      put(builder, table, values, "ID", "name", "url");
    }
  }

  private void edges(SplittableRandom random, InMemoryTables.Builder builder) {
    for (int p = 0; p < rows("Post"); p++) {
      builder.edge("containerOf", index(random, rows("Forum"), 1.5), p);
    }
    oneEach(random, builder, "commentHasCreator", "Comment", "Person", 2.0, 1.0, false);
    oneEach(random, builder, "postHasCreator", "Post", "Person", 2.0, 1.0, false);
    many(random, builder, "hasInterest", "Person", "Tag", 6, 1.5, -1, 0, false);
    many(
        random, builder, "hasMember", "Forum", "Person", 40, 1.0, memberHub, memberHubDegree, true);
    oneEach(random, builder, "hasModerator", "Forum", "Person", 1.0, 1.0, false);
    many(random, builder, "commentHasTag", "Comment", "Tag", 3, 1.5, -1, 0, false);
    many(random, builder, "forumHasTag", "Forum", "Tag", 5, 1.0, -1, 0, false);
    many(random, builder, "postHasTag", "Post", "Tag", 4, 1.5, -1, 0, false);
    oneEach(random, builder, "hasType", "Tag", "Tagclass", 1.5, 1.0, false);
    oneEach(random, builder, "commentIsLocatedIn", "Comment", "Place", 1.0, 1.0, false);
    oneEach(random, builder, "organisationIsLocatedIn", "Organisation", "Place", 1.0, 1.0, false);
    oneEach(random, builder, "personIsLocatedIn", "Person", "Place", 1.0, 1.0, false);
    oneEach(random, builder, "postIsLocatedIn", "Post", "Place", 1.0, 1.0, false);
    int places = rows("Place");
    for (int p = 1; p < places; p++) {
      long parent =
          p < 6 ? 0 : p < 50 ? random.nextInt(6) : 6 + random.nextInt(Math.min(44, p - 6));
      builder.edge("isPartOf", p, parent);
    }
    for (int c = 1; c < rows("Tagclass"); c++) {
      builder.edge("isSubclassOf", c, random.nextInt(c));
    }
    many(random, builder, "knows", "Person", "Person", 8, 1.0, knowsHub, knowsHubDegree, true);
    many(random, builder, "likeComment", "Person", "Comment", 6, 2.0, -1, 0, true);
    many(random, builder, "likePost", "Person", "Post", 6, 2.0, -1, 0, true);
    for (int c = 0; c < rows("Comment"); c++) {
      if (c > 0 && random.nextDouble() < 0.3) {
        builder.edge("replyOfComment", c, random.nextInt(c));
      } else {
        builder.edge("replyOfPost", c, index(random, rows("Post"), 1.0));
      }
    }
    for (int p = 0; p < rows("Person"); p++) {
      if (random.nextDouble() < 0.5) {
        builder.edge(
            "studyAt", p, index(random, rows("Organisation"), 1.0), 1990L + random.nextInt(30));
      }
    }
    int people = rows("Person");
    for (int p = 0; p < people; p++) {
      int degree = (int) (3 * Math.pow(random.nextDouble(), 2));
      TreeSet<Integer> chosen = new TreeSet<>();
      for (int d = 0; d < degree; d++) {
        chosen.add(index(random, rows("Organisation"), 1.0));
      }
      for (int organisation : chosen) {
        builder.edge("workAt", p, organisation, 1995L + random.nextInt(25));
      }
    }
  }

  private void oneEach(
      SplittableRandom random,
      InMemoryTables.Builder builder,
      String rel,
      String src,
      String dst,
      double skew,
      double share,
      boolean timestamped) {
    for (int s = 0; s < rows(src); s++) {
      if (random.nextDouble() < share) {
        int d = index(random, rows(dst), skew);
        if (timestamped) {
          builder.edge(rel, s, d, timestamp(random));
        } else {
          builder.edge(rel, s, d);
        }
      }
    }
  }

  /**
   * Per source row, a random degree up to {@code maxDegree} (or {@code hubDegree} for row {@code
   * hub}) of heavy-headed destination draws, deduplicated and in destination order; no self-loop.
   */
  private void many(
      SplittableRandom random,
      InMemoryTables.Builder builder,
      String rel,
      String src,
      String dst,
      int maxDegree,
      double skew,
      int hub,
      int hubDegree,
      boolean timestamped) {
    for (int s = 0; s < rows(src); s++) {
      int degree = s == hub ? hubDegree : (int) (maxDegree * Math.pow(random.nextDouble(), 2));
      TreeSet<Integer> chosen = new TreeSet<>();
      for (int d = 0; d < degree; d++) {
        chosen.add(index(random, rows(dst), skew));
      }
      if (src.equals(dst)) {
        chosen.remove(s);
      }
      for (int d : chosen) {
        if (timestamped) {
          builder.edge(rel, s, d, timestamp(random));
        } else {
          builder.edge(rel, s, d);
        }
      }
    }
  }

  /** A heavy-headed index in {@code [0, n)}: {@code floor(n * u^(1 + skew))}. */
  private static int index(SplittableRandom random, int n, double skew) {
    return Math.min((int) (n * Math.pow(random.nextDouble(), 1.0 + skew)), n - 1);
  }

  private static <T> T pick(SplittableRandom random, List<T> values, double skew) {
    return values.get(index(random, values.size(), skew));
  }

  private Long timestamp(SplittableRandom random) {
    return EPOCH_MICROS + random.nextLong(timestampSpanSeconds) * 1_000_000L;
  }

  private static Object maybe(SplittableRandom random, double nullShare, Object value) {
    return random.nextDouble() < nullShare ? null : value;
  }

  private static List<String> names(String format, int count) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      names.add(format.formatted(i));
    }
    return names;
  }

  private static Object[][] columns(int width, int rows) {
    return new Object[width][rows];
  }

  private static void put(
      InMemoryTables.Builder builder, String table, Object[][] columns, String... properties) {
    for (int i = 0; i < properties.length; i++) {
      builder.column(table, properties[i], columns[i]);
    }
  }
}
