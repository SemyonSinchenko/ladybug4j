
        MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place),
              (p)-[:hasInterest]->(t:Tag)
        WHERE pl.name = "Glasgow" AND t.name = "Napoleon"
        RETURN p.firstName, p.lastName;
    