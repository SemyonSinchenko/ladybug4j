MATCH (m:Post:Comment)-[:postHasCreator|commentHasCreator]->(p:Person)
RETURN count(*) AS messages, min(m.length) AS minLength, max(m.length) AS maxLength
