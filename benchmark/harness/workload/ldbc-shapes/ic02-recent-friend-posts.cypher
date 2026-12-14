MATCH (p:Person {ID: {{person}}})-[:knows]-(f:Person)<-[:postHasCreator]-(m:Post)
WHERE m.creationDate < timestamp('2012-07-01 00:00:00')
RETURN f.ID, f.firstName, m.ID, m.creationDate ORDER BY m.creationDate DESC, m.ID LIMIT 20
