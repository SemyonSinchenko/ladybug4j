MATCH (p:Person {ID: {{person}}})-[:knows*1..3]-(f:Person)
WHERE f.firstName = '{{firstName}}' AND f.ID <> {{person}}
RETURN DISTINCT f.ID, f.lastName ORDER BY f.lastName, f.ID LIMIT 20
