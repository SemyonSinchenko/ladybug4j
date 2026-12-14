MATCH (p:Person {ID: {{person}}})-[:knows*1..2]-(f:Person)-[w:workAt]->(o:Organisation)-[:organisationIsLocatedIn]->(c:Place)
WHERE f.ID <> {{person}} AND w.workFrom < 2010 AND c.name = 'China'
RETURN DISTINCT f.ID, o.name, w.workFrom ORDER BY w.workFrom, f.ID, o.name LIMIT 10
