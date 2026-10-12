
        MATCH (c:Comment)-[:commentHasCreator]->(creator:Person),
              (c)-[:replyOfPost]->(post:Post)-[:postHasCreator]->(creator)
        RETURN COUNT(DISTINCT c.ID) > 0 AS has_self_reply;
    