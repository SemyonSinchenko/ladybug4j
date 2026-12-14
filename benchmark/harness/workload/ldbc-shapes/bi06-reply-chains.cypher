MATCH (c:Comment)-[:replyOfComment]->(c2:Comment)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p:Person)
WHERE c.length > c2.length
RETURN count(*) AS chains, count(DISTINCT p) AS creators
