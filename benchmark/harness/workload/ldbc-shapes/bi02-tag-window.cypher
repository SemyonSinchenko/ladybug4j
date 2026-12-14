MATCH (c:Comment)-[:commentHasTag]->(t:Tag)
WHERE c.creationDate >= timestamp('2012-01-01 00:00:00') AND c.creationDate < timestamp('2012-04-01 00:00:00')
RETURN t.name, count(*) AS comments ORDER BY comments DESC, t.name LIMIT 20
