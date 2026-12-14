MATCH (p:Person {ID: {{person}}})-[:knows*1..2]-(f:Person)<-[h:hasMember]-(forum:Forum)
WHERE f.ID <> {{person}} AND h.joinDate > timestamp('2012-01-01 00:00:00')
RETURN forum.ID, forum.title, count(DISTINCT f) AS members ORDER BY members DESC, forum.ID LIMIT 20
