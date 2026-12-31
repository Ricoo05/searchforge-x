# Engineering tradeoffs

- One redo segment per batch reduces repeated writes. Copies of changed posting maps,
  checkpoint cost and startup replay are the tradeoffs. See [storage](STORAGE_ENGINE.md).
- Immutable reader snapshots make ownership and memory visibility clear. Old snapshots
  remain live while queries reference them; JVM garbage collection decides reclamation.
- Startup reanalysis validates stored postings against documents and analyzer configuration.
  This adds startup time and memory. Checksums alone would not detect a validly checksummed
  semantic mismatch between those structures.
- Atomic marker publication determines which log records to replay. Directory forces
  add commit latency on supported platforms. Physical power loss remains untested.
- [Managed placement](MANAGED_AND_HYBRID.md) allows worker replacement while adding two
  durable copies per update, serialized log replay and a single coordinator dependency.
- Exact cosine scan keeps the vector path inspectable and increases CPU cost per query.
  The spelling-based hybrid scored below BM25 on SciFact. It remains opt-in.
- Standard collections favor readable code and clear invariants. Boxed TreeMap postings
  have poor memory locality; measurements should guide an array/iterator redesign.
- Shared statistics make shard scores comparable. Two network phases add overhead, and
  concurrent writes can invalidate the query's generation vector. There is no global
  ingestion transaction or persistent multi-request snapshot lease.
- Available-shard statistics let PARTIAL results remain interpretable within the available
  corpus. They are not directly score-comparable with a later COMPLETE response.
- Fixed queues reject overload instead of accumulating unlimited work. Correct callers
  must handle 503, cancellation and timeout; interruption is cooperative.
- HTTP JSON keeps the four-process protocol inspectable and avoids generated RPC tooling.
  Spring Boot/gRPC were preferred starting options, not mandatory; the small bounded API
  uses JDK HTTP directly. Input, identity, generation and size validation remain explicit.
- A materialized top window provides stable offsets after writes and worker loss at the
  cost of per-query memory and extra scoring. Arbitrary queries over old data are unsupported.
- Followers improve read coverage after failure. Restricting failover to verified revisions
  deliberately sacrifices availability if a copy is behind or the coordinator is cold.
- The frontend exposes measured request time and actual worker responses. It does not
  synthesize health or throughput. A local-only unauthenticated admin interface is suitable
  for this demo; public deployment requires authentication, authorization and TLS.
