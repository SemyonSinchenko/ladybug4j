MATCH (c:Comment)-[:commentIsLocatedIn]->(pl:Place), (c)-[:commentHasTag]->(t:Tag)
RETURN pl.name, t.name, count(*) AS comments ORDER BY comments DESC, pl.name, t.name LIMIT 20
