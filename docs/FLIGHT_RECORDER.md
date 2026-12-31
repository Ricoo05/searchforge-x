# Search Flight Recorder

A running example of a ranking question is "Did this result move because its text changed, because another document was indexed, or because a worker dropped out?" SearchForge saves the ranking, the BM25 inputs and the exact shard revisions used for a specific query. It can then compare them with a fresh execution.

## Try it

Use JDK 21 and Apache Maven 3.9.x. The automated demo requires Python 3.12 with its standard library. Node 24 and npm build the optional browser app. Run from the repository root.

```sh
npm ci --prefix web
npm run build --prefix web
mvn clean verify
python scripts/flight_demo.py --samples 100
```

The demo starts two primary JVMs, a read-only follower of shard 0 and a coordinator on fresh loopback ports. It owns its temporary directories under `target` and terminates only its child processes. It seeds 200 documents, pins the top results, deletes ID 1 and repeatedly replaces ID 200. Every write must be searchable on the next read and every saved page must match. After confirming the follower's revision, it kills primary 0, then the follower. Expect COMPLETE via replica, PARTIAL with shard 0 missing, identical saved pages, then the original live ranking after primary recovery. Use `--output report.json` for timings.

For the three-shard browser app, run `java -cp target/searchforge-x-0.1.0-SNAPSHOT.jar dev.searchforge.distributed.ClusterMain data/local 8090` or use Compose as described in the README. In a disposable cluster, load the sample corpus, search for `search`, then use Document studio to index ID 7 with text `search search search`. Return to Search explorer and choose **Compare with live**. Expand a document to inspect the two scores and term contributions. **Run search** starts a new recording. The default three-worker setup retains the single-copy failure demonstration.

## Read and write paths

```mermaid
flowchart LR
  UI[Browser or HTTP client] --> C[Coordinator]
  C -->|route writes by ID| P[Primary]
  P -->|force and publish| W[Immutable WAL segments]
  R[Read-only follower] -->|pull successive records| P
  R --> D[Independent WAL]
  C -->|statistics and ranking| P
  C -->|verified read fallback| R
  C --> F[Bounded recorded windows]
  F -->|page and compare| UI
```

1. The coordinator validates the query, fans out statistics requests and checks the shard, shard count, role, term keys and revision. A shard contributes at most once. It sums document counts, retained lengths and document frequencies across participants. Terms are deduplicated and sorted.
2. The scoring RPC specifies the same generation and content revision. Each worker keeps the latest four immutable views, including its head. A writer can advance three times between phases without losing the original view. If a reader is gone, the coordinator can retry the same revision on the follower within the remaining deadline. If scoring still fails, the whole attempt fails. A fresh request may succeed with different coverage.
3. Scoring uses global BM25, k1 1.2 and b 0.75. Results sort by descending score and ascending ID. A missing shard at statistics time produces PARTIAL over the available corpus. The denominator, term frequencies across documents and average length can all differ from COMPLETE. Zero usable shards produces FAILED.
4. A recording materializes the first 1,000 hits or all matches if fewer, plus their evidence. It pins a query and version vector, not a reusable snapshot for arbitrary queries. Replaying executes the saved query again and compares the two windows. Live writes, worker restarts, compaction and lost replicas cannot mutate the stored page.
5. Each recorded version includes generation, chained revision, source and `visibleSinceMillis`. That wall clock marks local publication or recovery on the serving process. It resets on restart. It is neither source event time nor a cross-machine latency measure. Use generation receipts and an immediate read for freshness verification.

## HTTP walkthrough

All calls use POST with JSON. These examples assume a disposable coordinator at port 8090.

```sh
url=http://127.0.0.1:8090
post_searchforge() {
  curl -fsS -H 'Content-Type: application/json' --data "$2" "$url/$1"
}
post_searchforge ingest '{"upserts":[{"id":1,"text":"red fox","metadata":{}},{"id":2,"text":"fox","metadata":{}}],"deletes":[]}'
pin=$(post_searchforge record '{"query":"fox","offset":0,"limit":1,"timeoutMillis":5000}')
echo "$pin"
token=$(printf '%s' "$pin" | python -c 'import json,sys; print(json.load(sys.stdin)["token"])')
post_searchforge ingest '{"upserts":[{"id":1,"text":"fox fox fox","metadata":{}}],"deletes":[]}'
post_searchforge page "{\"token\":\"$token\",\"offset\":1,\"limit\":1}"
post_searchforge replay "{\"token\":\"$token\",\"topK\":10,\"timeoutMillis\":5000}"
```

| Route | Contract |
| --- | --- |
| `/search` | Existing live query and response, no retained window. |
| `/record` | Same input as search. Returns token, query, timestamps, versions, global statistics and a nested result. Check result.status. A failed attempt has an empty token. |
| `/page` | Token, offset and limit, with offset + limit at most 1,000. Reads from the coordinator only. Unknown or expired token returns HTTP 409. |
| `/replay` | Token, topK from 1 to 100, timeoutMillis from 1 to 30,000. Returns before and after recordings, samePositions, overlap and changes over the union of both top-K lists. A successful after recording has its own token. Failed live searches have no diff. |
| `/diagnostics` | Primary health and counters. Configured followers add replica state, generation and whether the revision matches the last primary observed by a search or write. |

Each side of a change includes rank, hit, full-document length, content fingerprint (text and ordered metadata), matching term counts and individual BM25 contributions. A missing side serializes as null. A changed fingerprint can reflect metadata alone. An unchanged document can change score when global statistics shift. An item outside the comparison window may still be indexed. ENTERED_TOP_K and LEFT_TOP_K describe membership, never proof of creation or deletion. SHARD_MISSING and SHARD_RESTORED distinguish coverage changes. Multiple factors can co-occur. The comparison exposes observations, without claiming unique causal attribution.

## Boundaries and retention

Recordings are local to one coordinator process. They expire after ten minutes of monotonic time, FIFO eviction beyond 64 recordings or 32 MiB of serialized frame data, or process exit, whichever comes first. Expiration is checked on access and insertion. Expired entries may remain in memory until the next operation. The byte bound excludes Java object overhead, active requests and serialization buffers. A frame exceeding the budget is rejected. Recording asks each shard for up to 1,000 explanations, so it can cost more than a small live page. Worker responses are capped at 8 MiB. Deadlines cover shard RPCs, not end-to-end browser rendering. Saved snippets can outlive source deletion until eviction. Treat tokens as sensitive and use a trusted private network.

Each shard commits independently. A COMPLETE response can include revisions from different instants. A write acknowledgement covers the primary only. Unknown outcomes may have committed. Within a running coordinator the last observed generation bounds subsequent reads on that shard. There is no cross-coordinator guarantee, consensus, automatic promotion, or transactional multi-shard ingestion. See [storage](STORAGE_ENGINE.md) and [replication](DISTRIBUTED_SYSTEM.md).

## Why this scope

The original Java implementation already had a correctness oracle, a Lucene comparison and real network workers. Recording BM25 inputs keeps ranking changes inspectable with those baselines. Hybrid retrieval would require an embedding model, a vector index and evaluation of fusion quality. Elastic movement would require ownership epochs, a migration log and a cutover protocol that avoids scoring a document twice. Both remain follow-ons. No new native code or runtime service is required.
