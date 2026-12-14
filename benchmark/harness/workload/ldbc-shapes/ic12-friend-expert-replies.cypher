MATCH (p:Person {ID: {{person}}})-[:knows]-(f:Person)<-[:commentHasCreator]-(c:Comment)-[:replyOfPost]->(m:Post)-[:postHasTag]->(t:Tag)-[:hasType]->(tc:Tagclass)
WHERE tc.name = 'MusicalArtist'
RETURN f.ID, count(DISTINCT c) AS replies ORDER BY replies DESC, f.ID LIMIT 20
