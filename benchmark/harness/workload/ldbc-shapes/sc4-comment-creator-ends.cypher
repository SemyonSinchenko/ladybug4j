MATCH (c:Comment)-[:commentHasCreator]->(p:Person)
RETURN min(c.length) AS minLength, max(c.length) AS maxLength, min(p.birthday) AS firstBirthday, max(p.birthday) AS lastBirthday
