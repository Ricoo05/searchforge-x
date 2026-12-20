# SearchForge X project status

## What it is

A distributed document search engine that traces queries from positional postings and BM25 ranking through three worker processes to the results.

## Stack and layout

Java 21 and Maven for the coordinator, worker processes, and JUnit tests. The `web/` directory contains the React and TypeScript frontend with a Three.js cluster view. Docker Compose runs the local demo.

## How to run and test

Run `docker compose up --build`, open http://127.0.0.1:8090, and load the sample corpus. To build the frontend and run Maven verification, run `npm ci --prefix web`, `npm run build --prefix web`, then `mvn clean verify`.

Verified all 8 GitHub Actions jobs passed on commit `5e74eaac491f6872f37e6d7832838759637c4b19`.
The [Java correctness workflow](https://github.com/Ricoo05/searchforge-x/actions/runs/50673511981) passed all 5 jobs, including Docker, browser tests, and image scanning.
The [CodeQL workflow](https://github.com/Ricoo05/searchforge-x/actions/runs/50673512038) passed all 3 analyses.

## Done

Implemented positional indexing, Boolean and phrase queries, BM25 ranking, persistent index generations, partial results on worker failure, and an interactive cluster view.

## In progress

None.

## Next

## Known limits

Writes rebuild full index generations. Postings are memory-heavy and segments are limited to 256 MiB. The system lacks replication, global ingestion transactions, authentication, TLS, and a power-loss guarantee.
