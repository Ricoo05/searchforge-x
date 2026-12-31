# Incremental storage and crash recovery

## Commit and visibility

Each shard has an exclusive local file lock and a serialized writer. A batch is a set of unique positive IDs to upsert and a disjoint set to delete. Replacing a document removes its old postings before adding the new ones. A missing delete is harmless. Duplicate writes can advance the generation.

1. Construct an immutable positional index for just the upserts. Copy the document, length and term directories. Reanalyze the old versions of changed documents to remove their positions. Copy only affected term maps, share immutable positions and untouched posting lists, and adjust the corpus length by the delta. No query sees this candidate yet.
2. Force one immutable redo segment, `segment-N.sfx`. Its bytes are the previous 32-byte revision, a big-endian 32-bit count of tombstones, sorted big-endian 64-bit deleted IDs and a complete SFX1 payload for the upserts. The empty starting revision is 32 zero bytes. The new revision is SHA-256 over this record. The log record is also the incremental segment. No second append stream needs coordination.
3. Force `pending-N.manifest`, containing four-byte magic SFM2, the 64-bit generation and SHA-256 over the segment. On supported systems force the containing directory, atomically rename it to `commit-N.manifest`, then force the directory again before acknowledgment. This rename commits the batch. Publish the reader, then acknowledge. An I/O exception during update requires reopening the engine because publication may have succeeded.
4. Readers take an immutable reference. The distributed worker publishes its reader and matching revision together. Disk cleanup does not invalidate captured readers or recorded result windows.

This reduces steady-state durable write volume. It still copies top-level directories and whole affected posting maps, so updating a common term can be expensive. Full checkpoints require the complete corpus to fit the 256 MiB file limit. All postings remain in memory. No background merge or automatic truncation runs.

## Formats and recovery

SFX1 stores the generation, stop words, documents, metadata, and a sorted dictionary with gap-coded positional postings. IDs and position deltas use unsigned base-128 varints. Strings use length-prefixed strict UTF-8. A SHA-256 trailer covers the payload. Decoding reanalyzes documents and cross-checks all persisted postings.

On open, find the highest numbered commit and walk backward to a full base or generation 1. Then replay forward. Validate every required marker, file size, digest, parent revision, generation, analyzer configuration and posting list. Missing internal log records, corrupt segments or a spliced predecessor fail recovery. Unpublished segments and pending markers are ignored. The system cannot detect removal of the newest manifest with no later witness. Checksums detect accidental corruption and provide no authentication.

The original SFM1 marker is a complete SFX1 snapshot. It is a valid base with the segment digest as its revision. A new batch can append directly to a v1 directory. Back up the directory while stopped before upgrading. Older binaries cannot open the new markers. Upgrade all workers and coordinators together because internal RPCs also changed.

## Checkpoints and retention

`SearchEngine.compact()` first verifies the live chain. It forces a full `checkpoint-N.sfx` containing the preserved 32-byte head revision and an SFX1 snapshot. A forced SFM3 manifest replaces the head marker atomically, keeping its generation. Only then can obsolete checkpoints, older markers and their segments be reclaimed. Cleanup retains the same-generation segment as well as the checkpoint until a later compaction. Repeated compaction is safe. A crash before the swap leaves the original chain authoritative. After the swap recovery uses the checkpoint even if cleanup stopped midway.

All WAL records remain until explicit compaction. Compaction removes the history needed for a lagging follower to cross the checkpoint. Let replicas catch up first or bootstrap from a stopped copy. The sample HTTP server exposes no administrative compaction route. The Java API and write benchmark exercise this operation.

## Fault model

The commit path requires filesystem atomic moves and local locking. Staged child JVM halts cover mid-record and mid-manifest writes, both forces, publication, recovery and cleanup. Checkpoint I/O faults are injected at publication boundaries. These are process-crash and injected-error tests. Directory channels are forced during creation, commit and cleanup on non-Windows systems. Failure to open or force the directory fails the operation. Windows defaults to file forces and atomic rename because the JDK typically cannot open directory channels there. Set `-Dsearchforge.strictDurability=true` to require directory forces there too, which may prevent startup. Tests interrupt publication before and after rename. A crash after rename and before acknowledgment can leave a committed record. Power loss, kernel failure, disk exhaustion, hostile filesystem changes and network storage remain unverified. Recovery cost increases with retained history.

See [Flight Recorder](FLIGHT_RECORDER.md) for query retention and [verification](FLIGHT_VERIFICATION.md) for measured amplification.
