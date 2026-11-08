<!-- Checked examples for openspec/specs/parser/cypher/spec.md. Each cypher block is followed by its expectation. -->

```cypher
MATCH (a:Person) RETURN a.firstName; MATCH (b:Person) RETURN b.lastName;
```
<!-- expect: parsed 2 -->

```cypher
MATCH (f:Forum)-[:forumHasTag]->(:Tag)-[:hasType]->(:Tagclass {name: "Athlete"})
RETURN COUNT(DISTINCT f.ID) AS num_forums;
```
<!-- expect: parsed 1 -->

```cypher
MATCH (a:Person) WHERE a.x = 1 OR a.y = 2 AND a.z = 3 RETURN a.ID
```
<!-- expect: parsed 1 -->

```cypher
match (p:Person) where p.`first name` = 'Zoë' return p.ID limit 1
```
<!-- expect: parsed 1 -->

```cypher
RETURN 340282366920938463463374607431768211456
```
<!-- expect: conversion-error -->

```cypher
RETURN 01.5
```
<!-- expect: conversion-error -->

```cypher
RETURN '\uD83D\uDE00'
```
<!-- expect: unsupported INVALID_UNICODE_ESCAPE "'\uD83D\uDE00'" -->

```cypher
MATCH (a) WHERE a.x != 1 RETURN a
```
<!-- expect: parser-error Unknown operation '!=' -->

```cypher
MATCH (a) RETURN a.x = b.y = c.z
```
<!-- expect: parser-error Non-binary comparison (e.g. a=b=c) is not supported -->

```cypher
MATCH (a:Person)
```
<!-- expect: parser-error Invalid input <MATCH (a:Person)>: expected rule oC_SingleQuery -->

```cypher
MATCH (a:Person) SET a.x = 1 RETURN a
```
<!-- expect: unsupported SET_CLAUSE "SET a.x = 1" -->

```cypher
BEGIN TRANSACTION
```
<!-- expect: unsupported TRANSACTION "BEGIN TRANSACTION" -->

```cypher
MATCH (a:Person) RETURN a.*
```
<!-- expect: unsupported STAR_PROPERTY_LOOKUP ".*" -->
