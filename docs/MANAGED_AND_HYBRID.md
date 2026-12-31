# Managed shards and hybrid retrieval

## Run a failure drill

From a clean checkout with JDK 21, Maven 3.9.x and Python 3.12, run the following.

```sh
mvn clean verify
python scripts/managed_demo.py
python scripts/managed_demo.py --stress
```

The script starts three worker JVMs and a coordinator in a temporary directory with a random shared key and loopback ports. It inserts 30 documents, pins a search, kills the primary for shard 0 and waits for two healthy owners per partition. A replacement and a deletion then change the live ranking. The script verifies the original page, restarts the old worker, checks redistribution, kills and restarts the coordinator and verifies identical live results. Finally it kills two workers and checks read continuity and refusal of new writes. All children are disposable. Use `python scripts/flight_demo.py` for the original asynchronous follower, missing-shard and latency experiment.

The optional `--stress` run starts four workers, stops two and issues 42 seeded batches with 504 total upserts and deletes. After each batch it compares every returned ID and document against a Python dictionary. It then brings the first two workers back, waits for catch-up across multiple placement passes and stops the two workers that served the writes. The replacement pair must reproduce the exact BM25 response and the independently computed cosine ordering.

## Start a persistent cluster

The default Compose and ClusterMain examples keep their original data layout. Use fresh directories for managed mode. To include the UI, run `npm ci && npm run build` inside `web` before the Maven build. The following Bash commands start three managed workers and a coordinator from the repository root. Keep the shell open and use a second terminal for the requests below.

```sh
export SEARCHFORGE_CLUSTER_KEY="$(python -c 'import secrets; print(secrets.token_hex(24))')"
export SEARCHFORGE_BIND=127.0.0.1
jar=target/searchforge-x-0.1.0-SNAPSHOT.jar
main=dev.searchforge.distributed.ManagedMain
mkdir -p managed-data
for port in 8091 8092 8093; do
  java -cp "$jar" "$main" worker "$port" "managed-data/$port.ready" "managed-data/$port" 3 &
done
java -cp "$jar" "$main" coordinator 8090 managed-data/controller.ready managed-data/controller 3 \
  http://127.0.0.1:8091 http://127.0.0.1:8092 http://127.0.0.1:8093 &
jobs -l
```

Use `jobs -l` and stop only these jobs when finished. Restart with the same data paths, partition count and a shared key on all four processes. Open the app at <http://127.0.0.1:8090>. The diagram shows logical partitions. To see physical owners, POST an empty object to `/topology`. Wait for two owners per row before writing. The first URI is the serving primary and the second is its backup.

```sh
post() { curl -fsS -H 'Content-Type: application/json' -d "$2" "http://127.0.0.1:8090/$1"; echo; }
post topology '{}'
post ingest '{"upserts":[{"id":1,"text":"red fox","metadata":{"sfx.vector":"0,1"}},{"id":2,"text":"vulpine animal","metadata":{"sfx.vector":"1,0"}},{"id":3,"text":"fox","metadata":{"sfx.vector":"0.8,0.2"}}],"deletes":[]}'
post hybrid '{"query":"fox","vector":[1,0],"vectorWeight":0.8,"depth":3,"offset":0,"limit":3,"timeoutMillis":5000}'
post hybrid '{"query":"fox","vector":[],"vectorWeight":0.5,"depth":100,"offset":0,"limit":10,"timeoutMillis":5000}'
```

The first comparison includes document 2 through its supplied vector alone. The second uses built-in character similarity. The numbers in this fixture illustrate ranking mechanics. Meaningful embedding search requires the same model and coordinate system for documents and queries.

## Placement, durability and failures

- A logical partition is `id % count`, with a fixed count of 1–16. Its identity and process role are persisted under a writer lock. To change the count, reindex into fresh directories. Configure 2–16 trusted worker origins. Starting and stopping configured workers changes capacity live. Adding a new origin requires a coordinator restart. Separate processes may share a host and a failure domain.
- The coordinator polls workers every 500 ms after completion of the previous pass. It deduplicates process identities and rotates preferred pairs by shard across reachable origins in configuration order. A recovering node can receive up to 16 missing records per partition per pass. Each successor must match the local parent, generation and digest. The coordinator routes only to copies matching its durable head. It can use another matching copy while a preferred node catches up. It publishes an immutable routing table for readers. It balances partition counts without estimating load, size or migration cost.
- Only the coordinator sequences writes. It forces a local [redo record](STORAGE_ENGINE.md) per changed shard and sends it to the two selected owners. Workers expose no direct ingest endpoint. Promotion assigns the serving role and the first replication destination. Workers never independently originate writes. A stale worker cannot acknowledge a different history as a valid successor. A read may retry ranking on the backup at the same revision.
- Inspect each shard receipt. `ACKNOWLEDGED` means the coordinator and two workers committed that revision. `UNAVAILABLE` means fewer than two synchronized copies were selected, so this shard was refused before logging. `UNKNOWN` means the coordinator logged the record but could not confirm both copies. It may already be readable or become visible on catch-up. Transport errors and timeouts can also leave an uncertain outcome. Reconcile by reading before retrying. Retrying can advance the generation. Batches spanning shards can partially commit.
- A coordinator log I/O error stops further managed operations until recovery. Run one coordinator per cluster. Its directory is authoritative and must be protected and backed up. Losing the coordinator stops service until recovery. There is no consensus, leader election for the coordinator, or fencing across independent coordinator directories. Never start competing coordinators with cloned roots. Probes, replay and writes share a serialized control path, so slow workers can delay writes. Each RPC has a timeout, with no fixed failover deadline.
- Workers retain four recent readers per partition. Coordinator log records and inactive worker copies remain on disk indefinitely. Managed mode needs complete log history for empty worker bootstrap. Do not compact or prune these directories. Monitor capacity. A diverging worker requires a fresh directory and replay. Do not remove the authoritative log. Search recordings have separate [retention rules](FLIGHT_RECORDER.md).
- The shared key protects inventory and replication only. Public search, topology and ingest lack authentication. HTTP carries the key in cleartext. Use loopback or an isolated trusted network. Never expose the ports publicly. File and directory forces rely on the OS and storage stack. Actual power interruption has not been tested.

## Hybrid scoring contract

`POST /hybrid` works with both coordinator modes. All fields in the examples are required. The BM25 query uses existing syntax. The vector branch searches the entire covered corpus independently, so Boolean or phrase constraints only restrict BM25 candidates. Never use query syntax for access control. The API returns live results. The recorder continues to pin BM25 pages.

1. Collect the global BM25 top `depth` and its exact shard revisions. Retrieve each shard's top cosine scores from those same revisions. An unavailable initial shard reduces coverage. A missing reader, failed later phase or invalid response fails the attempt. Check `status`, `versions` and `missingShards`.
2. A supplied vector must contain 1–1,024 finite numbers with nonzero norm. Documents use comma-separated values in metadata field `sfx.vector`. Missing, malformed, non-finite, zero or differently sized vectors contribute only through BM25. Empty query vectors instead use 2,048 signed bins of hashed character trigrams after NFKC normalization and lowercasing. Only positive similarities enter that spelling list. Collisions can produce irrelevant matches. The built-in representation has no trained model.
3. Sort cosine candidates globally. Fuse the union of the first `depth` entries in each list. For weight `w` in [0,1], sum `(1-w)/(60+bm25Rank)` and `w/(60+vectorRank)` for present, active branches. Ranks start at one. Rank zero marks an absent contribution and its raw score is set to zero. Ties use ascending ID. At zero weight the vector RPC is omitted. At weight one the lexical phase still establishes the revision vector.
4. `page.candidates` counts the bounded union. Require `0 <= offset`, `limit >= 1`, `offset + limit <= depth <= 1000` and a 1–30,000 ms timeout. Separate requests can observe intervening writes. The browser runs an equal-weight live comparison with depth 100, showing ten results and their component ranks. This exact scan recomputes representations on demand. It suits small corpora and has linear scan cost.

See [verification and relevance measurements](UPGRADE_VERIFICATION.md) before choosing a ranking mode.
