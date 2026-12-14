MATCH (p:Person)<-[:commentHasCreator]-(c:Comment)
RETURN p.ID, count(*) AS comments ORDER BY comments DESC, p.ID LIMIT 20
