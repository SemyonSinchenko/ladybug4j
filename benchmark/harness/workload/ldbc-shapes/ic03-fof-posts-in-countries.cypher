MATCH (p:Person {ID: {{person}}})-[:knows*1..2]-(f:Person)<-[:postHasCreator]-(m:Post)-[:postIsLocatedIn]->(c:Place)
WHERE f.ID <> {{person}} AND (c.name = 'India' OR c.name = 'China')
RETURN f.ID, count(*) AS posts ORDER BY posts DESC, f.ID LIMIT 20
