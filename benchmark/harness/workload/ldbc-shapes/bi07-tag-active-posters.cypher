MATCH (t:Tag {name: '{{tag}}'})<-[:postHasTag|commentHasTag]-(m:Post:Comment)-[:postHasCreator|commentHasCreator]->(p:Person)
OPTIONAL MATCH (m)<-[:likePost|likeComment]-(l:Person)
OPTIONAL MATCH (m)<-[:replyOfPost|replyOfComment]-(c:Comment)
WITH p, m, count(DISTINCT l) AS likes, count(DISTINCT c) AS replies
WITH p, count(m) AS messages, sum(likes) AS likes, sum(replies) AS replies
RETURN p.ID, replies, likes, messages, messages + 2 * replies + 10 * likes AS score ORDER BY score DESC, p.ID LIMIT 100
