# Managed shards, hybrid ranking and runtime patch review

This follows [the first Flight Recorder release](FLIGHT_VERIFICATION.md). The measurements below use the Linux cloud workspace, Java 21 and loopback JVMs. See [setup and API examples](MANAGED_AND_HYBRID.md). They characterize these runs only. Browser tests and some benchmarks shared the machine.

## Failure cases and coverage

- **Storage.** Added directory forces at creation, publication and cleanup. JVM halt and injected-error cases include the points before and after manifest rename. Tests verify recovery and refusal of mismatched partition identity. Physical power interruption, a kernel crash, disk exhaustion and unreliable storage hardware were not simulated.
- **Placement.** Real worker and coordinator JVMs exercise a killed serving primary, simultaneous writes after promotion, deletion, restart from logs, returning stale worker, full read coverage on a single copy, refused writes and total worker loss. Inventory and apply require the shared key. A divergent preferred owner could strand a lagging spare. Placement now tries subsequent candidates until two verified copies are available. A dedicated HTTP fixture covers this case and duplicate process identities.
- **Retrieval.** A seeded exhaustive cosine sort over 500 vectors checks the bounded top-k implementation. Tests cover finite extremes, bad metadata, ties, pagination, independent vector-only hits, global fusion across three workers, partial coverage and rejection of mismatched vector revisions. The browser comparison leaves pinned pages intact.
- **HTTP.** During the four-worker stress run, a temporary diagnostic build traced 14 I/O errors to broken pipes writing responses. Speculative replica requests may already be cancelled by then. Previously the handler tried to send HTTP 500 on a broken stream. Response writes now occur outside the application exception handler. Serialization failure before transmission returns HTTP 500 and has a regression test.
- **Build.** The final `mvn spotless:apply clean verify` passed all 54 Java tests with zero failures, errors or skips. Python discovery passed six tests. Ruff checks, compilation, TypeScript, Prettier and Vite passed. npm audit reported zero vulnerabilities. All 48 Playwright tests passed locally against disposable JVMs with no retries, 16 each on Chromium, Firefox and WebKit. Local Playwright used cloud library paths and bypassed its redundant host dependency probe. Browser engines and accessibility checks ran. Maven reported overlapping shaded resources, Vite warned about a large graphics chunk, and Lucene used its non-incubator vector path.

[Four-worker stress run](../evidence/managed/stress.txt) matched an independent document oracle after each of 42 batches, then reproduced the full ranking and vector order after replacing both serving nodes. The run after the HTTP fix logged no request errors.

## Observations

[Managed demo transcript](../evidence/managed/demo.txt) records one transient I/O error during cold startup. Placement subsequently converged. The interval from starting the placement check after primary loss to two verified owners was 552 ms. Writing two partitions and replaying took 193.81 ms. All three partitions contributed. Nine of the first ten positions stayed unchanged. The returning worker caught up and the recovered coordinator returned the same live ranking. One remaining copy continued serving reads and refused writes. Each observation is a single sample.

[Flight demo](../evidence/managed/flight.txt) ran 20 writes on 200 documents with the default asynchronous follower. Nearest-rank p99 is the maximum at this sample size. Write p99 was 187.32 ms, write start through the first successful read was 293.30 ms, live search was 164.18 ms and pinned page was 46.09 ms. All 21 pinned reads matched. Failover retained full coverage, loss of the second copy reduced coverage to half and restart through verified replay took 1,603.45 ms. See the earlier report for the larger baseline.

[Write benchmark](../evidence/managed/writes.json) measured logical file sizes for 100 replacements on 1,000 documents. Full rebuild wrote 24,855,590 bytes versus 57,238 incremental bytes for 16,058 bytes of input. Amplification was 1,547.86× versus 3.56×, or 19.14× including one incremental checkpoint. Verified reopen took 246.92 ms versus 157.84 ms. This is a single-store comparison. Managed writes additionally persist two serving copies, with possible further replay during migration. These numbers exclude filesystem journaling, device effects and network traffic.

## Relevance

[Macro metrics](../evidence/managed/scifact.json) use BEIR SciFact with 5,183 documents and 300 test queries. Both fresh lexical runs matched their checked-in JSON results including scores. The offline evaluator uses bag-of-words claims. Hybrid uses a depth of 100 and equal weights.

| Method | nDCG@10 | Recall@100 | MRR@10 |
| --- | ---: | ---: | ---: |
| SearchForge BM25 | 0.66168 | 0.88589 | 0.62762 |
| Lucene reference | 0.66108 | 0.88922 | 0.62704 |
| BM25 plus hashed character trigrams | 0.56926 | 0.88400 | 0.52726 |

The built-in spelling branch lost relevance on this corpus. Keep BM25 as the default. Supplied embeddings were tested with numeric fixtures only. No trained embedding model was evaluated. This collection cannot establish general ranking quality.

## Runtime scan

[Cloud Trivy comparison](../evidence/managed/image.json) used the same application dependency set on the initial image and a locally patched copy of its Ubuntu runtime. The upgrade changed 40 installed packages and added none. High and critical findings were zero on both. Package findings fell from 181 medium and 12 low to 64 medium and 11 low across 32 distinct advisories. Trivy listed no fixed version for those remaining entries. Patch availability depends on Ubuntu and the scanner database. The Dockerfile upgrades installed packages at build time, so results can change. The GitHub image job separately builds and scans the full release image and saves the raw report. The gate includes unfixed high and critical findings.

## Reproduction

Run [quality checks](QUALITY_CHECKS.md), the [managed demo](MANAGED_AND_HYBRID.md) and the [baseline benchmark and dataset commands](FLIGHT_VERIFICATION.md#reproduce-from-a-clean-checkout). Use the following for the short repeat and hybrid comparison.

```sh
jar=target/searchforge-x-0.1.0-SNAPSHOT.jar
python scripts/flight_demo.py --samples 20
java -Xmx1250m -cp "$jar" dev.searchforge.benchmarks.EvaluateMain target/scifact/corpus.jsonl target/scifact/queries.jsonl target/hybrid.json --hybrid
python scripts/evaluate.py target/hybrid.json target/scifact/test.tsv target/hybrid-metrics.json
docker build --pull -t searchforge:scan .
trivy image --scanners vuln --format json --output target/image.json searchforge:scan
python scripts/check_image_scan.py target/image.json
```
