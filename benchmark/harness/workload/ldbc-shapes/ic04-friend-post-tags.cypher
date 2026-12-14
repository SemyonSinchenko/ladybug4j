MATCH (p:Person {ID: {{person}}})-[:knows]-(f:Person)<-[:postHasCreator]-(m:Post)-[:postHasTag]->(t:Tag)
WHERE m.creationDate >= timestamp('2011-01-01 00:00:00') AND m.creationDate < timestamp('2012-01-01 00:00:00')
RETURN t.name, count(*) AS posts ORDER BY posts DESC, t.name LIMIT 10
