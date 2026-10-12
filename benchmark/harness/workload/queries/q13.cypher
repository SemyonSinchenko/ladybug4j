
        MATCH (p:Person)<-[:commentHasCreator]-(c:Comment)<-[:likeComment]-(p2:Person)
        WHERE p.firstName = "Rafael" AND p.lastName = "Alonso"
        RETURN COUNT(DISTINCT p2.ID) AS num_persons;
    