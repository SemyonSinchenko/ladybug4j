# Spec Delta

## ADDED Requirements

### Requirement: Floating values export bit-exactly
`DOUBLE` and `FLOAT` columns produced by queries, whether decoded from storage, computed, folded from constants or supplied as parameters, SHALL export without a copy as `g` and `f`, and every exported value SHALL keep its bit pattern, NaN payloads and signed zeros included.

#### Scenario: Computed and stored special values
- **WHEN** `MATCH (n:T) RETURN n.d, n.f, n.d / 0.0, -n.d, CAST(n.d AS FLOAT)` is exported over rows holding NaN, -0.0, 0.0, ±inf and subnormals, and imported with pyarrow
- **THEN** every imported bit pattern equals the Java batch accessor's, the stored values equal the node-scan fixture's, and the export records no copied bytes for these columns

#### Scenario: Aggregate DOUBLE results
- **WHEN** `MATCH (n:T) RETURN AVG(n.i64), SUM(n.f)` is exported and imported with pyarrow
- **THEN** both columns have format `g`, and the imported values equal the Java batch accessor values bit for bit
