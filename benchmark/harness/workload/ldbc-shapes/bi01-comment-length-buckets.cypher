MATCH (c:Comment)
WHERE c.creationDate < timestamp('2012-06-01 00:00:00')
RETURN c.length / 40 AS bucket, count(*) AS comments, sum(c.length) AS total ORDER BY bucket
