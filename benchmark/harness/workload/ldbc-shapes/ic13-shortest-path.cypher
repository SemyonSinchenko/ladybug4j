MATCH (a:Person {ID: {{person}}}), (b:Person {ID: {{person2}}})
MATCH p = (a)-[:knows* SHORTEST 1..10]-(b)
RETURN length(p)
