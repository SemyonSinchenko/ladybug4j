MATCH (p:Person {ID: {{person}}})-[:knows*1..2]-(f:Person)<-[:commentHasCreator]-(c:Comment)
WHERE f.ID <> {{person}} AND c.creationDate < timestamp('2012-06-01 00:00:00')
RETURN f.ID, c.ID, c.creationDate ORDER BY c.creationDate DESC, c.ID LIMIT 20
