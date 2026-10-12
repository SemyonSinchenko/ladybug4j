
        MATCH (p:Person)<-[:hasModerator]-(f:Forum)
        WHERE p.birthday > DATE("1990-01-01")
          AND f.title CONTAINS "Emilio Fernandez"
        RETURN DISTINCT p.ID;
    