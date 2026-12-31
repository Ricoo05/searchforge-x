# SearchForge X architecture

For the new read, write and replication paths see the [Flight Recorder design](FLIGHT_RECORDER.md)
and [validation report](FLIGHT_VERIFICATION.md). The diagram shows the default single-copy setup.

The React/TypeScript interface calls the coordinator's search, ingestion and diagnostics
endpoints. Its Three.js topology is a visual model of the configured three-worker cluster;
worker colors and displayed metrics follow actual diagnostics. Animation illustrates request
activity, not packet timings. Search remains usable without WebGL. GPU resources and controls
are disposed on unmount; reduced-motion preferences and an explicit pause control are honored.

```mermaid
flowchart LR
  UI[React + interactive 3D topology] --> C[HTTP coordinator]
  C -->|statistics then scored query| W0[Worker JVM 0]
  C -->|statistics then scored query| W1[Worker JVM 1]
  C -->|statistics then scored query| W2[Worker JVM 2]
  W0 --> S0[Independent committed segments]
  W1 --> S1[Independent committed segments]
  W2 --> S2[Independent committed segments]
```

Java 21, one Maven artifact, package boundaries for analyzer, index, query and node.
Split deployment artifacts when inter-process execution requires them. Avoid empty modules.

Documents -> Analyzer -> immutable positional IndexSnapshot -> Query AST -> candidate sets
-> BM25 -> bounded top-K heap -> deterministic page.

The writer builds a delta and publishes a new immutable reader sharing untouched posting lists.
Invalid batches leave the reader unchanged. A failed disk operation can have an uncertain outcome.
Readers capture one generation.
IDs are positive caller-assigned longs; replacements preserve identity. Equal content with
different IDs is presently permitted. Metadata is immutable and not searchable.

Scoring: k1=1.2, b=.75, positive Robertson IDF. N includes empty documents; document
length is retained token count. Repeated query terms contribute once. Every matching
document is scored against the union of query terms. Ties use ascending document ID.

Query grammar: uppercase AND/OR, parentheses, double-quoted phrases; AND precedes OR.
Adjacent operands imply OR. Punctuation inside a bare operand produces an OR of its
analyzed tokens. No NOT, escaping, prefix, wildcard or field syntax. Unicode NFKC and
Locale.ROOT lowercase are shared by documents and queries. No stemming. Stop words
are off by default; enabling them preserves original positions but does not enforce
the identity of omitted words in phrase matches. Leading/trailing omitted words do
not constrain phrase boundaries. Empty analyzed operands match nothing.

The live /search route uses offsets and can move between requests. The browser uses /record
and /page for a stable top-1,000 window. /replay compares it with a new capture.

## Storage decision

Each forced WAL record doubles as an immutable positional segment. A manifest commits it.
Checkpoints consolidate live documents. See [storage](STORAGE_ENGINE.md) for recovery limits.
QueryExecutor bounds workers and queued requests, rejects overload, includes queue time
in deadlines and interrupts canceled work. Cancellation remains cooperative; some bulk
collection operations and analysis may finish before the next interruption check.

WorkerMain and CoordinatorMain implement two-phase statistics/scoring over HTTP JSON.
Shared corpus statistics and a checked generation vector preserve comparable BM25 scores.
See DISTRIBUTED_SYSTEM.md for the complete/partial/failed contract and consistency limits.

## Milestone gates

1. Correctness: known BM25 example, independent randomized document-scan oracle,
   phrases with repeated terms and gaps, malformed queries, updates/deletions,
   immutable snapshots, deterministic top-K and reproducible CLI demo.
2. Durability: actual persistent postings/metadata, restart equivalence, corruption
   rejection, tested crash boundaries, safe compaction, reader/writer stress tests.
3. Distribution: independent processes, single-node equivalence on fixed snapshots,
   global statistics, deadlines, malformed responses, explicit complete/partial/failed status.
4. Evidence: licensed corpus, reproducible measurements and relevance judgments,
   profiling and an optimization compared to its retained baseline.
5. Portfolio: real connected UI, technical documentation, teaching exercises and
   resume claims supported by repository evidence.

Do not mark a gate passed merely because its files exist.
