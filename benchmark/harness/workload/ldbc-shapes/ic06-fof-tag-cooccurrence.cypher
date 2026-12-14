MATCH (p:Person {ID: {{person}}})-[:knows*1..2]-(f:Person)<-[:postHasCreator]-(m:Post)-[:postHasTag]->(o:Tag)
WHERE f.ID <> {{person}}
RETURN o.name, count(DISTINCT m) AS posts ORDER BY posts DESC, o.name LIMIT 10
