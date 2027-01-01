# SearchForge X

[![Java correctness](https://github.com/Ricoo05/searchforge-x/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Ricoo05/searchforge-x/actions/workflows/ci.yml)

**Why did the same search return a different ranking?** SearchForge X records the exact
shard revisions, document snippets and BM25 inputs behind a search. Page through the
saved results while writes continue, then compare with live results to see changes in
documents, term statistics and shard coverage.

The Java 21 engine implements positional indexing, ranking, a checksummed write-ahead
log, incremental updates and optional read replicas. The React/TypeScript app shows
live worker diagnostics and the saved ranking side by side. MIT licensed.

[Flight Recorder walkthrough and API](docs/FLIGHT_RECORDER.md) · [Cloud verification and measurements](docs/FLIGHT_VERIFICATION.md)

**Try [managed shards and hybrid retrieval](docs/MANAGED_AND_HYBRID.md).** Kill a serving primary,
write through its replacement, watch a returning worker catch up, and verify the ranking after
coordinator restart. In the app, run a search and choose **Run live hybrid search** to inspect
BM25 and vector ranks. Existing deployments keep their original routing and scoring.
See [the follow-up measurements](docs/UPGRADE_VERIFICATION.md) for relevance, latency and image findings.

**Run the failure demos** with JDK 21, Apache Maven 3.9.x and Python 3.12 from a checkout.
It creates disposable worker directories and kills only its own worker JVMs.

```sh
mvn clean verify
python scripts/flight_demo.py
python scripts/managed_demo.py
```

**Try locally with Docker.** The [quick start](#run-locally) walks through loading the sample
documents and running your first search. The app runs on your machine at `http://127.0.0.1:8090`.

```mermaid
flowchart LR
  Browser[React search / document studio] --> Coordinator[Java coordinator]
  Coordinator --> W0[Worker 0 + persistent shard]
  Coordinator --> W1[Worker 1 + persistent shard]
  Coordinator --> W2[Worker 2 + persistent shard]
```

A custom Java 21 document-search engine with positional indexing, Boolean/phrase queries,
BM25 ranking, persistent generations and a real three-worker coordinator.
An inspectable engineering and learning project.

The core implements retrieval itself. It does not delegate indexing or serving to Lucene,
Elasticsearch or a hosted search service. A separate Lucene project supplies an independent
relevance reference only.

![Search explorer and live 3D cluster](evidence/ui-after/production-search.jpg)

## Run locally

### Docker quick start

Install and start [Docker with Compose v2](https://docs.docker.com/compose/install/).
Docker builds the Java backend and web frontend inside containers.

1. [Download the ZIP](https://github.com/Ricoo05/searchforge-x/archive/refs/heads/main.zip) and
   extract it, or clone the public repository with `git clone https://github.com/Ricoo05/searchforge-x.git`.
   Open a terminal in the folder containing `compose.yaml`.
2. Start the coordinator and its three workers. The first run downloads base images and build
   dependencies. The command returns when the services are healthy.

   ```sh
   docker compose up --build -d --wait
   ```

3. Open [the local demo](http://127.0.0.1:8090). Select **Document studio**, click **Load sample corpus**,
   and wait for **INDEXING COMPLETE**. This loads six documents into IDs 1–6 and replaces any existing
   documents at those IDs.
4. Select **Search explorer**, enter `"inverted index"` with the quotes, and click **Run search**.
   The results should include **How an inverted index works** with a BM25 score. Select a worker
   in the cluster view to inspect its shard.
5. Search for `search`. In Document studio, add ID 7 with text `search search search`.
   Return to Search explorer and choose **Compare with live**. Expand a changed document
   to see term contributions. Your saved pages stay fixed until expiry or eviction.

Run `docker compose down` in the same folder when finished. The Docker volumes retain your index
between runs. If startup fails, check that Docker is running and ports `8090`–`8093` are free. Use
`docker compose ps` and `docker compose logs` to check the services. The
[GitHub container job](https://github.com/Ricoo05/searchforge-x/actions/workflows/ci.yml) runs this
startup command and exercises the browser against the running backend.

### Run from source

Install Java 21, Maven 3.9.x, and Node.js 24 with npm. Python 3.12+ is used for metric reports.

```powershell
./scripts/build.ps1
./scripts/run-local.ps1
```

Open http://127.0.0.1:8090. The supervisor starts three worker JVMs and a coordinator JVM,
with persistent data in data/local. Ctrl+C stops its children. Worker failure leaves the
remaining services running so partial-result behavior can be demonstrated. Restart the
cluster to recover a failed worker from its storage.

The build helper detects this workspace's portable Java/Maven/npm when available. On
another machine, install the prerequisites or use the equivalent cross-platform commands:

```sh
npm ci --prefix web
npm run build --prefix web
mvn clean verify
java -cp target/searchforge-x-0.1.0-SNAPSHOT.jar dev.searchforge.distributed.ClusterMain data/local 8090
```

The 3D cluster supports orbit, zoom, pause and worker selection. Status and metrics use
actual backend responses; motion illustrates topology/request activity rather than packet
telemetry. Reduced motion and a WebGL fallback preserve the search workflow. The Document
studio routes stable-ID updates; sample loading replaces IDs 1–6 with six original documents.

The presentation uses a compact paper/charcoal/copper design system, an editorial result
list and an instrument-style diagnostics rail. [UI_UX_TRANSFORMATION_REPORT.md](docs/UI_UX_TRANSFORMATION_REPORT.md) records the
audit, preservation checks, independent reviews, responsive evidence and verification limits.

For a terminal-only demonstration: `./scripts/demo-cluster.ps1`. For the tiny in-memory
demo: `java -jar target/searchforge-x-0.1.0-SNAPSHOT.jar`.

## Implemented engineering

- NFKC Unicode analysis, position tracking, custom inverted index and immutable generations.
- Boolean precedence, phrases, BM25, bounded top-K and deterministic ID tie-breaking.
- Stable IDs, batch replacement/deletion, metadata and exact-text duplicate detection.
- Delta/varint persistent postings, checksums, atomic commit markers, recovery and
  explicit checkpoints. Each new WAL segment stores changed postings and tombstones.
- Serialized writers, concurrent snapshots, bounded query admission, deadlines and cancellation.
- Actual worker processes with independent storage, shared-statistics BM25, generation checks,
  explicit COMPLETE/PARTIAL/FAILED queries and ACKNOWLEDGED/UNKNOWN write outcomes.
- Materialized query windows, before/after explanations and revision-checked replica failover.
- Real connected React/TypeScript interface with interactive Three.js topology and diagnostics.

## Verification and measurements

The latest [upgrade verification](docs/UPGRADE_VERIFICATION.md) passed 54 Java tests, six
Python tests and 48 Playwright runs across Chromium, Firefox and WebKit. The earlier
[Flight Recorder report](docs/FLIGHT_VERIFICATION.md) has a BEIR SciFact comparison. See the
[recorder guide](docs/FLIGHT_RECORDER.md) for the pinned page contract and the
[storage guide](docs/STORAGE_ENGINE.md) for migration and retention.

### Historical v1 evidence

Three independent JVM trials per variant/size measured 10,000 and 100,000 synthetic documents.
For the 100,000-document mix, median p50 changed from 7.49 to 6.04 ms and observed sequential
throughput from 47.1 to 81.4 queries/second after the scoring optimization. This is a local
fixed-workload result. Posting fields used about 81.1% fewer bytes with delta/varint coding
than fixed-width representation. No production-scale claim is made.

SciFact relevance evaluation: 5,183 documents and 300 BEIR queries. SearchForge nDCG@10
was 0.661676, versus 0.661084 for the independently run Lucene BM25 reference. Tiny differences
are not a superiority claim. Raw runs, per-query metrics, hashes and permissions are retained.

Reproduction and limits: [BENCHMARKS.md](docs/BENCHMARKS.md) and [DATA_PROVENANCE.md](docs/DATA_PROVENANCE.md). No paid infrastructure or
public hosting is involved. The public source repository is
[Ricoo05/searchforge-x](https://github.com/Ricoo05/searchforge-x). Windows, Ubuntu and Docker
CI passed on application/test commit b6f22ec, including the new browser and security jobs;
evidence and scope are recorded in [CI_VALIDATION_REPORT.md](docs/CI_VALIDATION_REPORT.md).

## Read the design and learn it

[ARCHITECTURE.md](docs/ARCHITECTURE.md) explains boundaries; [ALGORITHMS.md](docs/ALGORITHMS.md) explains retrieval; [STORAGE_ENGINE.md](docs/STORAGE_ENGINE.md)
and [DISTRIBUTED_SYSTEM.md](docs/DISTRIBUTED_SYSTEM.md) state the exact consistency/recovery contracts. [TRADEOFFS.md](docs/TRADEOFFS.md),
[KNOWN_LIMITATIONS.md](docs/KNOWN_LIMITATIONS.md) and [ENGINEERING_ASSESSMENT.md](docs/ENGINEERING_ASSESSMENT.md) provide the skeptical assessment.

Begin with [JAVA_PREREQUISITES.md](docs/JAVA_PREREQUISITES.md) and [DSA_CONCEPTS.md](docs/DSA_CONCEPTS.md), then [LEARNING_ROADMAP.md](docs/LEARNING_ROADMAP.md) and
[BUILD_IT_YOURSELF.md](docs/BUILD_IT_YOURSELF.md). [INTERVIEW_GUIDE.md](docs/INTERVIEW_GUIDE.md) requires actual independent attempts;
[RESUME_EVIDENCE.md](docs/RESUME_EVIDENCE.md) contains three evidence-backed candidate bullets.
The project requirements are retained in [REQUIREMENTS.md](docs/REQUIREMENTS.md).

## Important remaining verification

GitHub Actions runs tests on Windows and Ubuntu and checks Compose startup, worker loss,
and recovery. See [GitHub Actions for main](https://github.com/Ricoo05/searchforge-x/actions?query=branch%3Amain)
for the current results.

The engine uses in-memory posting maps, a 256 MiB per-file cap and fixed logical partitions.
The default workers have static ownership and optional asynchronous followers. Managed mode
moves serving roles and requires two synchronized worker copies for acknowledgment.
It relies on a single durable coordinator. There is no global ingestion transaction, public API
authentication, built-in TLS or verified hardware power-loss guarantee.
Use trusted local data/directories; do not expose administrative ports publicly. Tested
process-crash recovery is narrower than general fault tolerance or production readiness.

## Security and quality automation

See [quality gates](docs/QUALITY_CHECKS.md) and [executed validation](docs/QUALITY_VALIDATION.md)
for CodeQL, image scanning, formatting and cross-browser accessibility checks.

Recent correctness fixes and regression evidence: [DEFECT_FIXES.md](docs/DEFECT_FIXES.md).
