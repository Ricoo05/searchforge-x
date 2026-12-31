# Flight Recorder verification

This report covers the first Flight Recorder release at `20c4dca`. See [follow-up verification](UPGRADE_VERIFICATION.md) for the next release.

The starting point was `1ef5805aa39fe57671a3f79b1d9497fadf23e4d2` on main. All measurements below were taken on one Debian 13 x86-64 cloud machine with two CPU equivalents and an 8 GiB memory limit. The source build used Amazon Corretto 21.0.13.1, Apache Maven 3.9.11, Node 24.22.3 and Python 3.12. The reference was built separately with Lucene 10.3.1.

## What changed and why

| Component inspected | Finding and response |
| --- | --- |
| Index and write path | The old update copied the corpus and reanalyzed all documents. The new path reanalyzes replacements and removed content, shares unchanged posting lists and publishes immutable readers. |
| Encoding and recovery | The old store wrote one full SFX1 segment per commit. The redo chain adds parent identity and tombstones. A checkpoint preserves revision identity. Recovery rejects a missing internal link, an unrelated but individually valid predecessor and a damaged payload. The full-snapshot import path now rejects non-increasing generations. |
| Parser, analyzer and BM25 | Kept production scoring and the independent document-scan oracle. Tested normalization, repeated terms, phrase gaps, ties, empty documents, extreme IDs and invalid batches. The independent Lucene comparison is below. |
| Routing and concurrency | Modulo routing was static and remains so. A worker previously required the current epoch and generation even between two RPCs. Workers now retain four revisions. The legacy worker endpoint still rejects stale requests. |
| Replication | There was no failover. Pull-based followers verify the chain before publication. A matching counter alone is insufficient. Tested follower downtime, catch-up, rejected writes, cold coordinator refusal, divergent histories and scoring-phase retry. |
| Coordinator and HTTP | Fixed media-type prefix acceptance, string-to-number coercion, null response handling and insufficient write receipt validation. Enabled TCP_NODELAY for small responses. The coordinator checks shard count, role, revision, cardinality, route, uniqueness, ordering and scores. |
| Recorder and UI | Independent live offset requests could skip or repeat documents. The browser now uses materialized pages. Replay reports coverage and term evidence, including membership changes without inferring deletion. Tests cover expiry, byte and count limits, failed live reads, concurrent access and a real replacement between pages. |
| Packaging and tools | A restrictive build umask produced a JAR unreadable by UID 10001 in the first cloud runtime image. The Dockerfile now explicitly copies it with mode 0644. Both Vite proxies route the new endpoints. |

## Executed checks

- Baseline from the unchanged source passed 32 Java tests. The final `mvn spotless:apply clean verify` passed **44 tests, zero failures, errors or skips**. Counts were Engine 9, Storage 10, Incremental 5, Distributed 11, Recorder 3, Concurrency 2, QueryExecutor 3 and BenchmarkCodec 1. The executable JAR demo returned both expected matches. Maven reported shade warnings for overlapping Jackson resources and module descriptors.
- The finite exhaustive check covers all **4,096 ordered transitions** over three IDs and four states per slot. It compares encoded bytes, lengths and the unchanged old snapshot against full reconstruction. Another seeded test applies 400 mixed batches with checkpoints and reopens, checking 2,000 query results plus postings and lengths. The original child-JVM crash tests ran alongside injected checkpoint failures. These finite tests cannot establish absence of all bugs.
- Python unittest discovery passed 5 tests. Ruff formatting, fatal lint rules and compileall passed. npm CI, Prettier, TypeScript and Vite passed. The existing Three.js chunk triggered the bundle size warning.
- **45 of 45 Playwright runs passed** on a disposable JVM cluster and again on four Compose services. Each run covered 15 tests on each of Chromium, Firefox and WebKit, including automated accessibility checks. The cloud account lacked sudo. Missing browser libraries were extracted from Debian packages locally and linked into the WebKit bundle. Its host library preflight could not see the user-installed GLES library, so the redundant host probe was disabled after testing dynamic loading. All three actual browsers ran with no test filters.
- Compose smoke checks passed COMPLETE with IDs 1, 2, 3, PARTIAL with 2, 3 after stopping worker 1, then COMPLETE after restart. The stock Docker build hit the cloud proxy CA during npm install. The cloud-only build used mounted CA certificates, HTTPS for Ubuntu packages and the host-verified shaded JAR copied into the same patched Temurin runtime. The initial apt CA mount needed readable permissions. The first packaged image failed to read the JAR, then passed with the Dockerfile mode fix. The Compose override selected this image for all four services. Every archive entry in the container JAR matched the final host build. An unmodified end-to-end Dockerfile build in this environment remains unverified.
- Reconstructed the seven-document example from repository evidence and sample text, wrote it with v1 and opened its directories with v2. The first cold comparison under build load failed on the first query with worker I/O errors. No difference in stored files was observed. After warming both clusters, all six saved queries and diagnostics matched, including generations. All 18 assertions/groups in the historical browser regression passed using a headless Playwright adapter on port 5274. The expected invalid-query HTTP 400 appeared in the console. The adapter recorded no development axe reports. The separate Playwright accessibility tests ran in all three browsers. No external production cluster was contacted.
- npm audit reported zero vulnerabilities. The OSV batch check reported no findings in the 12 Maven coordinates resolved by the project script.
- The credential-pattern scan found no matches across 428 historical blobs and 224 current files before commit. Trivy 0.77.0 scanned both Ubuntu 26.04 and the Java artifact in the tested image. The repository image gate passed with **zero HIGH or CRITICAL** findings. The Java scan returned no findings. Ubuntu had **181 MEDIUM and 12 LOW** package findings across 87 distinct advisories. Trivy listed fixed versions for 118 package findings. These remain open in the tested image. The initial Java database download exhausted cloud scratch disk space. A retry with a checksum-verified in-memory cache completed both scans.
- Windows, hosted GitHub Actions, CodeQL, actual index disk exhaustion, kernel failure and power loss were outside the executed Linux checks.

## Update and recovery measurements

[Write experiment](../evidence/flight/writes.json) uses the same 1,000 seeded documents and 100 one-document replacements in both paths. The control rebuilds complete snapshots and commits with the retained SFM1 format. The initial load is excluded. Amplification is application file bytes written divided by 16,058 input text bytes. It excludes filesystem metadata, device writes, replica traffic and write combining.

| Mode | Bytes written | Amplification | Verified reopen before cleanup |
| --- | ---: | ---: | ---: |
| Full generations | 24,855,590 | 1,547.86× | 63.25 ms |
| Incremental | 57,238 | 3.56× | 148.37 ms |
| Incremental plus one checkpoint | 307,409 | 19.14× | Unmeasured after checkpoint |

The full control wrote 434.25 times the incremental bytes, or 80.86 times the bytes including a checkpoint. Uncompacted recovery took longer because it replayed 101 records. These are single observations with filesystem cache effects.

## Freshness, coverage and ranking

The [live experiment](../evidence/flight/live.json) used 200 seed documents, two primaries, one asynchronous follower and one coordinator. All 100 acknowledged replacements appeared in the first subsequent search for their unique token. Write-to-read time includes network and query time and upper-bounds visibility for these probes. The test kept 101 out of 101 pinned first-page reads identical. The live top ten shared nine IDs and nine positions with the original. Killing the primary preserved the full live result including scores through the replica. Killing both copies dropped coverage to one of two shards. Restart through a verified complete replay took 1,538.41 ms.

| Operation in ms | p50 | p95 | p99 |
| --- | ---: | ---: | ---: |
| Write request to ACK | 19.717 | 65.915 | 99.788 |
| Write start through first successful read | 49.760 | 181.323 | 295.551 |
| Live HTTP search | 31.517 | 90.808 | 309.332 |
| Saved page | 3.457 | 12.576 | 31.429 |

A separate [network benchmark](../evidence/flight/network.json) loaded 10,000 documents on three workers, warmed up 35 times and checked 420 measured queries against the local engine. Hit counts, ordered IDs and scores within 1e-12 matched. Pooled distributed p50/p95/p99 were 25.855/112.034/229.646 ms. The corresponding local values were 2.423/22.758/79.295 ms. Both experiments use nearest-rank percentiles and sequential clients. The host was shared with background downloads. These small samples are observations, not a service-level objective.

## Relevance

The pinned SciFact inputs passed the repository checksum checks. After an incomplete archive transfer the download was retried. The test included 5,183 documents, 300 queries and 339 judgments. Fresh SearchForge and Lucene runs and per-query metrics exactly matched their respective checked-in JSON data. Both used analyzed natural-language claims and top 100 retrieval. Lucene used its standard float scoring and quantized length norms.

| Engine | nDCG@10 | Recall@10 | Recall@100 | MRR@10 |
| --- | ---: | ---: | ---: | ---: |
| SearchForge | 0.661676 | 0.790944 | 0.885889 | 0.627618 |
| Lucene | 0.661084 | 0.790944 | 0.889222 | 0.627037 |

Both ranked the same document first in 295 queries. The first ten IDs in order agreed for 116 queries. Small metric differences on this one collection do not establish general superiority.

## Reproduce from a clean checkout

Use the [setup and demo](FLIGHT_RECORDER.md) and [quality commands](QUALITY_CHECKS.md). Run the network benchmark only against fresh, disposable directories because it writes IDs 1 through 10,000. Start its cluster in a separate terminal and stop it after the benchmark.

```sh
jar=target/searchforge-x-0.1.0-SNAPSHOT.jar
java -Xmx1g -cp "$jar" dev.searchforge.benchmarks.WriteBenchmark target
python scripts/flight_demo.py --samples 100 --output target/live.json
# Separate terminal
java -cp target/searchforge-x-0.1.0-SNAPSHOT.jar dev.searchforge.distributed.ClusterMain target/network-data 8390
# Original terminal
java -Xmx1g -cp "$jar" dev.searchforge.benchmarks.NetworkBenchmarkMain http://127.0.0.1:8390 target/network.json
python scripts/prepare_scifact.py target/scifact --cache target/downloads
mvn -f benchmarks/lucene/pom.xml clean verify
java -Xmx1g -cp "$jar" dev.searchforge.benchmarks.EvaluateMain target/scifact/corpus.jsonl target/scifact/queries.jsonl target/run.json
java -cp benchmarks/lucene/target/lucene-reference-0.1.0.jar dev.searchforge.reference.LuceneReference target/scifact/corpus.jsonl target/scifact/queries.jsonl target/reference.json
python scripts/evaluate.py target/run.json target/scifact/test.tsv target/run-metrics.json
python scripts/evaluate.py target/reference.json target/scifact/test.tsv target/reference-metrics.json
```
