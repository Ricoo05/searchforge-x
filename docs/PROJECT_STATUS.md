# SearchForge X project status

## What it is

A distributed document search engine that traces queries from positional postings and BM25 ranking through three worker processes to the results.

## Stack and layout

Java 21 and Maven for the coordinator, worker processes, and JUnit tests. The `web/` directory contains the React and TypeScript frontend with a Three.js cluster view. Docker Compose runs the local demo.

## How to run and test

Run `docker compose up --build -d --wait`, open http://127.0.0.1:8090, and follow the [README quick start](../README.md#docker-quick-start) to load and search the sample corpus. To build the frontend and run Maven verification, run `npm ci --prefix web`, `npm run build --prefix web`, then `mvn clean verify`.
Verified without signing in that the [public repository](https://github.com/Ricoo05/searchforge-x) and README open, HTTPS cloning works, and the ZIP contains the Docker build files.

All 8 GitHub Actions checks passed on main at [`bed65ae`](https://github.com/Ricoo05/searchforge-x/commit/bed65aec36999de584a05820ba79c3ad498efd27).
The [Java correctness workflow](https://github.com/Ricoo05/searchforge-x/actions/runs/50678813459) passed all 5 jobs, including Docker startup and browser tests.
The [CodeQL workflow](https://github.com/Ricoo05/searchforge-x/actions/runs/50678813436) passed all 3 analyses.

All 11 dependency PRs (#1 through #11) merged through [PR #14](https://github.com/Ricoo05/searchforge-x/pull/14), updating Maven plugins, JUnit, GitHub Actions, and frontend test tooling.
See [GitHub Actions for main](https://github.com/Ricoo05/searchforge-x/actions?query=branch%3Amain) for current verification.

## Done

Implemented positional indexing, Boolean and phrase queries, BM25 ranking, persistent index generations, partial results on worker failure, and an interactive cluster view.

See [Flight Recorder](FLIGHT_RECORDER.md) for incremental segments, optional replicas,
pinned pages and rank comparisons. [Cloud verification](FLIGHT_VERIFICATION.md) covers
the upgrade separately from the earlier CI references above.

## Known limits

See [known limitations](KNOWN_LIMITATIONS.md) for retention, static routing, asynchronous
replication, local-only deployment and the process-crash fault model.
