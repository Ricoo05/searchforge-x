# SearchForge X project status

## What it is

A distributed document search engine that traces queries from positional postings and BM25 ranking through three worker processes to the results.

## Stack and layout

Java 21 and Maven for the coordinator, worker processes, and JUnit tests. The `web/` directory contains the React and TypeScript frontend with a Three.js cluster view. Docker Compose runs the local demo.

## How to run and test

Run `docker compose up --build`, open http://127.0.0.1:8090, and load the sample corpus. To build the frontend and run Maven verification, run `npm ci --prefix web`, `npm run build --prefix web`, then `mvn clean verify`.

Verified 8 of 8 GitHub Actions jobs passed on November 16, 2026, at commit `34eb660f3a324c1cf1b3b906bd8b33959d524826`: 5 [Java correctness jobs](https://github.com/Ricoo05/searchforge-x/actions/runs/43873025966) and 3 [CodeQL analyses](https://github.com/Ricoo05/searchforge-x/actions/runs/43868993985).

## Done

Implemented positional indexing, Boolean and phrase queries, BM25 ranking, persistent index generations, partial results on worker failure, and an interactive cluster view.

## In progress

None.

## Next

## Known limits

Writes rebuild full index generations. Postings are memory-heavy and segments are limited to 256 MiB. The system lacks replication, global ingestion transactions, authentication, TLS, and a power-loss guarantee.
