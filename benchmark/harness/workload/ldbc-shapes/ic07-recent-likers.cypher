MATCH (p:Person {ID: {{person}}})<-[:postHasCreator]-(m:Post)<-[l:likePost]-(f:Person)
RETURN f.ID, max(l.creationDate) AS latest, count(*) AS likes ORDER BY latest DESC, f.ID LIMIT 20
