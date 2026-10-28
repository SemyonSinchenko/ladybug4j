<!-- Checked examples for openspec/specs/planner/logical-query/spec.md. Each cypher block is followed by its expectation. -->

```cypher
MATCH (p:Person)<-[:postHasCreator]-(post:Post)
WHERE p.firstName = "Lei" AND p.lastName = "Zhang" AND post.content CONTAINS "Zulu"
RETURN post.ID
```
<!-- expect: plan HJ(post._ID){E(post)Filter()Filter()S(p)}{Filter()S(post)} -->

```cypher
MATCH (c:Comment)-[:commentHasCreator]->(creator:Person),
      (c)-[:replyOfPost]->(post:Post)-[:postHasCreator]->(creator)
RETURN COUNT(DISTINCT c.ID) > 0 AS has_self_reply
```
<!-- expect: plan HJ(c._ID,creator._ID){E(creator)E(post)S(c)}{E(creator)S(c)} -->

```cypher
MATCH (a:Person), (t:Tag) WHERE a.ID = t.ID RETURN a.ID
```
<!-- expect: plan Filter()CP(){S(a)}{S(t)} -->

```cypher
RETURN 1 < 2
```
<!-- expect: plan  -->

```cypher
MATCH (p:Person) RETURN p
```
<!-- expect: unsupported LBJ-binder-unsupported-types -->
