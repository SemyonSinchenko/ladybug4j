MATCH (p:Person {ID: {{person}}})<-[:postHasCreator]-(m:Post)<-[:replyOfPost]-(c:Comment)-[:commentHasCreator]->(a:Person)
RETURN a.ID, c.ID, c.creationDate ORDER BY c.creationDate DESC, c.ID LIMIT 20
