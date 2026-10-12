
        MATCH (p:Person)-[:workAt]->(o:Organisation)
        WHERE o.name = "Nova_Air" AND p.lastName CONTAINS "Bravo"
        RETURN p.ID;
    