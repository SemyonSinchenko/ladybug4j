
        MATCH (f:Forum)-[:hasMember]->(p:Person)
        WHERE f.title CONTAINS "John Brown"
          AND p.lastName CONTAINS "Choi"
        RETURN DISTINCT p.firstName, p.lastName
        LIMIT 10;
    