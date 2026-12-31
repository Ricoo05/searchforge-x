# Known limitations

The project is an educational engineering portfolio implementation.
It has not undergone production validation. Tests demonstrate finite scenarios, not an
absence of bugs. Passing the repository tests does not establish personal interview readiness.

Each update copies in-memory directories and affected posting maps. Recovery replays all
retained records since the last checkpoint. Checkpoints and segments must each fit 256 MiB.
Compaction is explicit. Crash tests cover process termination, with no power-loss, kernel-crash,
network-filesystem or actual disk-exhaustion guarantee.

IDs map to fixed logical partitions. Default followers pull asynchronously and serve reads only
at verified revisions. [Managed mode](MANAGED_AND_HYBRID.md) moves serving roles among
configured workers. It requires one durable coordinator and retains the entire log.
There is no coordinator election, global snapshot transaction or exactly-once delivery. A write without acknowledgment may have committed.
Scoring can fail if a requested view has been evicted. Check PARTIAL and FAILED even on HTTP 200.

Queries: no NOT, escaping, prefix, wildcard, field queries, spelling correction, stemming
or built-in neural model. Hybrid search accepts caller-supplied embeddings or uses spelling similarity. Stop-word-filtered phrases only enforce retained terms and gaps.
Local page window is capped at 10,000; the distributed page window is capped at 1,000.
Independent live searches can skip or repeat results during ingestion. Recorded windows expire
after ten minutes at most and can be evicted sooner. Coordinator restart loses all tokens. Returned distributed snippets
are a leading 512-code-point excerpt, not query-centered highlighted passages.

Operations lack built-in TLS and public API authentication. Managed replication uses a shared key. Services bind to host loopback only by default. See FLIGHT_VERIFICATION.md for the tested Linux and container configurations. No application hosting is deployed.
The caller must not expose worker/admin ports publicly. Single writer ownership relies on
local filesystem locks. Administrator paths and configured worker endpoints are trusted.

Evidence: synthetic workloads do not establish production scale or relevance. Desktop
background activity is not fully controlled. Latency samples are small for p99 inference;
reported tails are observations. Heap-used observations are not peak process RSS. Relevance
is evaluated on one small scientific dataset, with binary judgments and no parameter tuning.
Lucene uses quantized norms and float scoring, so rank differences must be investigated
without assuming either implementation is universally superior.
