# Payment claim history benchmark

Run `./gradlew :capabilities:asset-gateway-cardano:claimHistoryBenchmark` with the build's Yano inputs.
The fixture generates 16 outstanding claims, one per shard, with all remaining claims paid. Each pass
checks one shard and compares its root with an independent full rebuild. The cold and restart passes start
with empty caches. The warm passes reuse the append-only index and recheck outstanding claims.

The following single run used Java 25 on macOS with a 5 GiB heap limit and local Yano `330415890`.
Reads count committed query calls. Times include decoding and mirror preparation. They exclude signing,
transaction assembly, network, disk and L1 confirmation. Used heap is a process sample after each pass,
including objects awaiting collection. Warm timings are illustrative and sensitive to JIT and GC.

```csv
claims,phase,reads,ms,usedHeapMiB
1000,full-settle,1064,23.296,79
1000,full-relay,2001,31.406,13
1000,cold-settle,2001,19.974,38
1000,warm-settle,18,0.198,39
1000,warm-relay,18,0.349,39
1000,restart,2001,5.552,63
10000,full-settle,10626,35.849,137
10000,full-relay,20001,172.084,371
10000,cold-settle,20001,220.631,603
10000,warm-settle,18,0.144,603
10000,warm-relay,18,0.108,605
10000,restart,20001,165.304,835
100000,full-settle,106251,391.571,863
100000,full-relay,200001,1108.861,1089
100000,cold-settle,200001,405.544,1097
100000,warm-settle,18,0.169,1097
100000,warm-relay,18,0.335,1097
100000,restart,200001,427.278,1151
1000000,full-settle,1062501,1891.035,593
1000000,full-relay,2000001,3985.719,2092
1000000,cold-settle,2000001,3637.995,452
1000000,warm-settle,18,0.171,452
1000000,warm-relay,18,0.079,452
1000000,restart,2000001,3640.926,983
```

Startup remains linear in history. The cache is in memory, scoped to one executor and discarded on restart.
It retains paid identifiers by vault and shard and builds tries only for requested shards. The independent
reconciliation pass retains its full walk. A live root mismatch prevents submission. These measurements
do not cover the independent exit app's historical shard walk.
