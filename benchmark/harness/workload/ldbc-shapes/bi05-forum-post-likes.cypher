MATCH (f:Forum)-[:containerOf]->(m:Post)<-[:likePost]-(p:Person)
WHERE m.length > 100
RETURN f.ID, count(*) AS likes ORDER BY likes DESC, f.ID LIMIT 20
