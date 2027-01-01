#!/usr/bin/env python3
"""Writes the compute workload: CPU-bound expression queries for code-generation gates.

`compute.queries.json` runs on the LDBC SNB SF1 dataset (`ldbc-snb-sf1`): boolean logic, arithmetic,
transcendental and date-part functions, a regular expression, sparse time windows inside joins and a
selective extend, adapted to the LDBC schema from the maintainer's custom benchmark suites (boolean,
math, datetime, strings, sparse). A `-ctl` query is the same query with its string result replaced by
an integer code, or its comparison pushed into the branches by hand. Sums of inexact double values are
rounded to one decimal, so that the order of a parallel sum does not change the checksum.

`compute-types.queries.json` runs on the typed dataset (`types-small`): a filter over one sum of k
fallible terms and a fused `sum` of k terms, the ladder that sizes generated methods.

`compute.mechanisms.json` names what each query stresses. Stdlib only; the offline check in `check`
regenerates all three files and compares them.

usage: generate.py [--check]
"""
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
LDBC_FILE = HERE / "compute.queries.json"
TYPES_FILE = HERE / "compute-types.queries.json"
MECHANISMS_FILE = HERE / "compute.mechanisms.json"
SCHEMA = "ladybug4j.benchmark-queries/1"

TAGS = ("['Adolf_Hitler', 'Augustine_of_Hippo', 'Genghis_Khan', 'Wolfgang_Amadeus_Mozart', "
        "'Muammar_Gaddafi', 'Napoleon', 'Pablo_Picasso', 'Frank_Sinatra', 'Elizabeth_II', "
        "'George_W._Bush', 'Barack_Obama', 'Fidel_Castro', 'Mao_Zedong', 'Joseph_Stalin', "
        "'Winston_Churchill', 'Jesus', 'Aristotle', 'Plato', 'Charles_Darwin', 'Isaac_Newton']")

B2_MATCH = ("MATCH (p:Person)-[:likeComment]->(m:Comment)-[:commentHasCreator]->(c:Person)\n"
            "WHERE (p.gender = c.gender) XOR (p.browserUsed = m.browserUsed) XOR (m.length > 100)\n")
B2_CASE = ("CASE WHEN p.gender = c.gender AND p.browserUsed = c.browserUsed THEN {0} "
           "WHEN p.gender = c.gender THEN {1} "
           "WHEN p.browserUsed = m.browserUsed OR c.browserUsed = m.browserUsed THEN {2} ELSE {3} END")
B4_MATCH = ("MATCH (m:Post)-[:postHasCreator]->(p:Person)\n"
            "WHERE NOT (m.language = 'en' AND m.length > 50) AND (m.imageFile IS NULL OR p.gender = 'female') "
            "AND {0}\n")
B4_RETURN = ("RETURN count(*) AS posts, count(m.language) AS withLanguage, count(m.content) AS withContent, "
             "sum(CASE WHEN m.content IS NULL THEN 1 ELSE 0 END) AS nullContent, "
             "sum(CASE WHEN m.language IN ['zh', 'tk'] THEN 1 WHEN m.language IS NULL THEN -1 ELSE 0 END) AS score")

# (name, mechanism, origin in the maintainer's custom suites, Cypher)
LDBC_QUERIES = [
    ("b1-bool-knows", "nested AND/OR/NOT over string columns of both ends of a relationship", "custom/boolean",
     "MATCH (a:Person)-[:knows]-(b:Person)\n"
     "WHERE (a.gender = 'male' AND (b.browserUsed IN ['Chrome', 'Firefox'] OR NOT (b.locationIP STARTS WITH '1')))\n"
     "   OR (a.gender = 'female' AND NOT (b.browserUsed = 'Safari' OR (b.gender = 'female' AND a.browserUsed <> b.browserUsed)))\n"
     "   OR (NOT (a.browserUsed = 'Opera') AND b.browserUsed = 'Opera' AND a.locationIP < b.locationIP)\n"
     "RETURN count(*) AS pairs"),
    ("b2-bool-case", "XOR filter over three joined nodes, string CASE grouping key", "custom/boolean",
     B2_MATCH + "RETURN " + B2_CASE.format("'twin'", "'gender'", "'browser'", "'other'")
     + " AS kind, count(*) AS likes\nORDER BY kind"),
    ("b2-bool-case-ctl", "b2-bool-case with an integer grouping key", "custom/boolean",
     B2_MATCH + "RETURN " + B2_CASE.format(1, 2, 3, 4) + " AS kind, count(*) AS likes\nORDER BY kind"),
    ("b3-bool-work", "boolean filter over timestamps, integers and strings of a two-hop path, count distinct",
     "custom/boolean",
     "MATCH (a:Person)-[k:knows]-(b:Person)-[w:workAt]->(c:Organisation)\n"
     "WHERE (k.creationDate < timestamp('2011-01-01 00:00:00') AND NOT (w.workFrom < 2005 OR a.gender = b.gender))\n"
     "   OR (k.creationDate >= timestamp('2011-01-01 00:00:00')\n"
     "       AND (w.workFrom IN [2001, 2003, 2005, 2007, 2009] OR NOT (a.browserUsed = b.browserUsed))\n"
     "       AND NOT (b.creationDate >= timestamp('2011-01-01 00:00:00') AND w.workFrom > 2008))\n"
     "RETURN count(*) AS paths, count(DISTINCT c) AS companies"),
    ("b4-bool-coalesce", "null tests and a compared string COALESCE in the filter, conditional sums",
     "custom/boolean",
     B4_MATCH.format("coalesce(m.language, p.browserUsed) <> 'Firefox'") + B4_RETURN),
    ("b4-bool-coalesce-ctl", "b4-bool-coalesce with the comparison pushed into the branches", "custom/boolean",
     B4_MATCH.format("CASE WHEN m.language IS NULL THEN p.browserUsed <> 'Firefox' "
                     "ELSE m.language <> 'Firefox' END") + B4_RETURN),
    ("b5-bool-tag", "string IN lists, STARTS WITH and a string CASE grouping key", "custom/boolean",
     "MATCH (m:Comment)-[:commentHasTag]->(t:Tag)\n"
     f"WHERE t.name IN {TAGS}\n"
     "  AND NOT m.browserUsed IN ['Internet Explorer', 'Opera']\n"
     "  AND (m.length IN [1, 2, 3, 4, 5, 6, 7, 8, 9, 10] OR NOT m.locationIP STARTS WITH '1')\n"
     "RETURN CASE WHEN m.length < 10 THEN 'short' WHEN m.length < 100 THEN 'medium' ELSE 'long' END AS size, "
     "count(*) AS comments\nORDER BY size"),
    ("m1-math-filter", "integer modulo and double arithmetic in a filter, integer and double division sums",
     "custom/math",
     "MATCH (m:Comment)-[:commentHasCreator]->(p:Person)\n"
     "WHERE m.length % 7 = 3 AND m.length * 1.5 - 20.0 > 40.0\n"
     "RETURN count(*) AS messages, sum(m.length * 0.25 + 1.0) AS weighted, sum(m.length / 8) AS intDiv, "
     "sum(m.length / 8.0) AS dblDiv"),
    ("m2-math-round", "floor, ceil, round, abs and sqrt sums per group", "custom/math",
     "MATCH (m:Comment)-[:commentHasCreator]->(p:Person)\n"
     "RETURN p.gender AS gender, sum(floor(m.length / 4.0)) AS sumFloor, sum(ceil(m.length / 4.0)) AS sumCeil,\n"
     "       sum(round(m.length / 4.0, 0)) AS sumRound, sum(abs(m.length - 100)) AS sumAbs, "
     "round(sum(sqrt(m.length)), 1) AS sumSqrt\nORDER BY gender"),
    ("m3-math-trans", "logarithms, powers and trigonometric functions summed per group", "custom/math",
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)\n"
     "RETURN p.browserUsed AS browser, round(sum(ln(c.length + 1.0)), 1) AS sumLn, round(sum(log10(c.length + 1.0)), 1) AS sumLog10,\n"
     "       round(sum(2.718281828459045 ^ (c.length / 1000.0)), 1) AS sumExp, round(sum(c.length ^ 0.75), 1) AS sumPow,\n"
     "       round(sum(sin(c.length) * sin(c.length) + cos(c.length)), 1) AS sumTrig, "
     "round(sum(atan2(c.length, 100.0)), 1) AS sumAtan2\nORDER BY browser"),
    ("ts1-date-parts", "date parts of a timestamp as grouping keys and sums", "custom/datetime",
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)\n"
     "WITH c.creationDate AS ts\n"
     "RETURN date_part('year', ts) AS year, date_part('month', ts) AS month, count(*) AS comments,\n"
     "       sum(date_part('day', ts)) AS sumDay, sum(date_part('hour', ts)) AS sumHour, "
     "sum(date_part('minute', ts)) AS sumMinute\nORDER BY year, month"),
    ("ts2-date-week", "day of week and week of a timestamp and a date, CASE and arithmetic over them",
     "custom/datetime",
     # Native numbers Sunday 0 and Ladybug4j Sunday 1 (Spark's DOW), so the query uses only
     # comparisons and differences of two days of the week, which both numberings give alike.
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)\n"
     "WITH date_part('dayofweek', c.creationDate) AS dow, date_part('week', c.creationDate) AS week,\n"
     "     date_part('dayofweek', p.birthday) AS bdow\n"
     "RETURN CASE WHEN dow = bdow THEN 0 WHEN dow > bdow THEN 1 ELSE 2 END AS relation, count(*) AS comments,\n"
     "       sum(week) AS sumWeek, sum(dow - bdow) AS sumDifference,\n"
     "       sum(CASE WHEN week > 26 THEN dow - bdow ELSE 0 END) AS sumLateDifference\n"
     "ORDER BY relation"),
    ("s1-regex", "a regular expression over message content, count distinct", "custom/strings",
     "MATCH (m:Comment)-[:commentHasCreator]->(p:Person)\n"
     "WHERE m.content =~ '.*[0-9]{4}.*'\n"
     "RETURN count(*) AS messages, count(DISTINCT p) AS creators"),
    ("p1-sparse-10pct", "a two-month timestamp window inside a four-node path", "custom/sparse",
     "MATCH (f:Person)-[:knows]-(p:Person)-[:likeComment]->(m:Comment)-[:commentHasCreator]->(c:Person)\n"
     "WHERE m.creationDate >= timestamp('2011-09-01 00:00:00') AND m.creationDate < timestamp('2011-11-01 00:00:00')\n"
     "RETURN count(*) AS paths"),
    ("p2-sparse-1pct", "a five-day timestamp window inside a four-node path", "custom/sparse",
     "MATCH (f:Person)-[:knows]-(p:Person)-[:likeComment]->(m:Comment)-[:commentHasCreator]->(c:Person)\n"
     "WHERE m.creationDate >= timestamp('2011-10-01 00:00:00') AND m.creationDate < timestamp('2011-10-06 00:00:00')\n"
     "RETURN count(*) AS paths"),
    ("x1-selective-extend", "a selective conjunction on the far end of a two-hop extend", "custom/sparse",
     "MATCH (p:Person)-[:knows]->(f:Person)-[:knows]->(ff:Person)\n"
     "WHERE ff.gender = 'female' AND ff.birthday >= date('1989-01-01') AND ff.browserUsed = 'Opera' "
     "AND f.locationIP STARTS WITH '2'\n"
     "RETURN count(*) AS paths"),
]

LADDER_COLUMNS = ("i64", "i32", "i16", "i8", "u32", "u16", "u8")
FILTER_TERMS = (8, 12, 16, 20, 24, 32, 48)
SUM_TERMS = (14, 16)


def terms(k: int) -> str:
    """k fallible terms (`CAST(...) % m`, m from 7), cycling over the integer columns."""
    return " + ".join(f"(CAST(n.{LADDER_COLUMNS[i % len(LADDER_COLUMNS)]} AS INT64) % {7 + i})"
                      for i in range(k))


def types_queries() -> list[tuple[str, str, str]]:
    ladder = [(f"flt-k{k:03d}", f"a filter over one sum of {k} fallible terms",
               f"MATCH (n:T) WHERE ({terms(k)}) % 3 = 0 RETURN count(*)") for k in FILTER_TERMS]
    ladder += [(f"sum-k{k:03d}", f"a fused sum of {k} fallible terms",
                f"MATCH (n:T) RETURN sum({terms(k)})") for k in SUM_TERMS]
    return ladder


def documents() -> dict[Path, str]:
    def query_file(queries):
        return json.dumps({"schema": SCHEMA, "queries": [{"name": query[0], "cypher": query[-1]}
                                                         for query in queries]}, indent=2) + "\n"
    mechanisms = {"ldbc-snb-sf1": {name: {"mechanism": mechanism, "origin": origin}
                                   for name, mechanism, origin, _ in LDBC_QUERIES},
                  "types-small": {name: {"mechanism": mechanism, "origin": "generated-method size ladder"}
                                  for name, mechanism, _ in types_queries()}}
    return {LDBC_FILE: query_file(LDBC_QUERIES),
            TYPES_FILE: query_file(types_queries()),
            MECHANISMS_FILE: json.dumps(mechanisms, indent=2) + "\n"}


def main() -> int:
    check = sys.argv[1:] == ["--check"]
    if sys.argv[1:] not in ([], ["--check"]):
        print(__doc__.strip().splitlines()[-1], file=sys.stderr)
        return 2
    stale = []
    for path, text in documents().items():
        if check:
            if not path.is_file() or path.read_text(encoding="utf-8") != text:
                stale.append(path.name)
        else:
            path.write_text(text, encoding="utf-8")
    if stale:
        print(f"compute workload files differ from the generator: {', '.join(stale)}; run make compute-queries",
              file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
