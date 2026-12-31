package dev.searchforge.storage;

import dev.searchforge.analyzer.Analyzer;
import dev.searchforge.index.Document;
import dev.searchforge.index.IndexSnapshot;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;

/** Exclusive owner of a directory; atomic immutable commit markers are the commit point. */
public final class GenerationStore implements AutoCloseable {
  public enum Stage {
    SEGMENT_MID_WRITE,
    SEGMENT_FORCED,
    MANIFEST_MID_WRITE,
    MANIFEST_FORCED,
    DATA_DIRECTORY_FORCED,
    MANIFEST_RENAMED,
    COMMIT_PUBLISHED,
    RECOVERY_SEGMENT_READ
  }

  @FunctionalInterface
  public interface Fault {
    void at(Stage stage) throws IOException;
  }

  private final Path directory;
  private final FileChannel lockChannel;
  private final FileLock lock;
  private final Fault fault;
  // Windows does not support directory FileChannels. Strict mode never downgrades.
  private final boolean syncDirectories =
      !System.getProperty("os.name").startsWith("Windows")
          || Boolean.getBoolean("searchforge.strictDurability");

  public boolean directorySyncEnabled() {
    return syncDirectories;
  }

  private void forceDirectory(Path path) throws IOException {
    if (!syncDirectories) return;
    try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
      channel.force(true);
    }
  }

  private boolean closed;

  public GenerationStore(Path directory) throws IOException {
    this(directory, ignored -> {});
  }

  public GenerationStore(Path directory, Fault fault) throws IOException {
    this.directory = directory.toAbsolutePath();
    this.fault = fault;
    var created = new ArrayList<Path>();
    for (Path p = this.directory; p != null && !Files.exists(p); p = p.getParent()) created.add(p);
    Files.createDirectories(this.directory);
    forceDirectory(this.directory);
    for (Path p : created) forceDirectory(p.getParent());
    lockChannel =
        FileChannel.open(
            this.directory.resolve("writer.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE);
    FileLock acquired;
    try {
      acquired = lockChannel.tryLock();
      if (acquired == null) throw new IOException("Index directory is already open");
    } catch (IOException | RuntimeException ex) {
      lockChannel.close();
      throw ex;
    }
    lock = acquired;
  }

  /** Bind the managed data directory before its first use, under the writer lock. */
  public synchronized void bindPartition(String role, int shard, int count) throws IOException {
    ensureOpen();
    Path file = directory.resolve("partition");
    String expected = role + " " + shard + " " + count;
    if (Files.notExists(file)) {
      try (var markers = Files.newDirectoryStream(directory, "commit-*.manifest")) {
        if (markers.iterator().hasNext()) throw new IOException("Unbound, nonempty partition");
      }
      Files.writeString(file, expected, StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC);
      forceDirectory(directory);
    }
    if (!Files.readString(file).equals(expected))
      throw new IOException("Partition assignment mismatch");
  }

  private static final int FULL = 0x53464d31, REDO = 0x53464d32, CHECKPOINT = 0x53464d33;
  private static final int MAX_BYTES = 256 * 1024 * 1024;
  private long head = -1;
  private byte[] revision = new byte[32];

  public synchronized String revision() {
    return HexFormat.of().formatHex(revision);
  }

  private record Marker(int type, byte[] digest) {}

  private Path marker(long n) {
    return directory.resolve("commit-" + n + ".manifest");
  }

  private Path data(long n, int type) {
    return directory.resolve((type == CHECKPOINT ? "checkpoint-" : "segment-") + n + ".sfx");
  }

  private Marker readMarker(long n) throws IOException {
    Path file = marker(n);
    if (Files.size(file) != 44) throw new IOException("Invalid commit manifest length");
    var buffer = ByteBuffer.wrap(Files.readAllBytes(file));
    int type = buffer.getInt();
    if ((type != FULL && type != REDO && type != CHECKPOINT) || buffer.getLong() != n)
      throw new IOException("Invalid commit manifest");
    byte[] hash = new byte[32];
    buffer.get(hash);
    return new Marker(type, hash);
  }

  private long latest() throws IOException {
    long latest = 0;
    try (var files = Files.newDirectoryStream(directory, "commit-*.manifest")) {
      for (Path file : files) {
        String name = file.getFileName().toString();
        try {
          long n = Long.parseLong(name.substring(7, name.length() - 9));
          if (n <= 0 || !file.equals(marker(n))) throw new IOException("Invalid commit name");
          latest = Math.max(latest, n);
        } catch (NumberFormatException ex) {
          throw new IOException("Invalid commit name", ex);
        }
      }
    }
    return latest;
  }

  /** Find the nearest complete base, then verify every link up to the newest commit. */
  public synchronized IndexSnapshot recover(Analyzer analyzer) throws IOException {
    ensureOpen();
    long last = latest(), first = last;
    while (first > 1 && readMarker(first).type() == REDO) first--;
    var snapshot = new IndexSnapshot(List.of(), analyzer, 0);
    byte[] chain = new byte[32];
    for (long n = first; n > 0 && n <= last; n++) {
      Marker m = readMarker(n);
      Path file = data(n, m.type());
      if (Files.size(file) > MAX_BYTES) throw new IOException("Segment exceeds 256 MiB");
      byte[] bytes = Files.readAllBytes(file);
      if (!Arrays.equals(m.digest(), SegmentCodec.digest(bytes)))
        throw new IOException("Committed segment checksum mismatch");
      fault.at(Stage.RECOVERY_SEGMENT_READ);
      try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
        if (m.type() == REDO) {
          if (!Arrays.equals(chain, in.readNBytes(32))) throw new IOException("Broken WAL chain");
          int count = in.readInt();
          if (count < 0 || count > in.available() / 8) throw new IOException("Invalid deletes");
          var deletes = new HashSet<Long>();
          for (int i = 0; i < count; i++)
            if (!deletes.add(in.readLong())) throw new IOException("Duplicate tombstone");
          var delta = SegmentCodec.decode(in.readAllBytes(), analyzer);
          snapshot = snapshot.apply(delta, deletes, analyzer);
        } else {
          if (m.type() == CHECKPOINT) chain = in.readNBytes(32);
          snapshot = SegmentCodec.decode(in.readAllBytes(), analyzer);
        }
        if (snapshot.generation() != n) throw new IOException("Generation mismatch");
        if (m.type() != CHECKPOINT) chain = m.digest();
      } catch (IllegalArgumentException | ArithmeticException ex) {
        throw new IOException("Invalid WAL record", ex);
      }
    }
    head = last;
    revision = chain;
    return snapshot;
  }

  /** The immutable positional delta doubles as the redo log record. */
  public synchronized void append(
      IndexSnapshot delta, Set<Long> deletes, Optional<String> expectedRevision)
      throws IOException {
    ensureOpen();
    if (head < 0 || delta.generation() != head + 1) throw new IOException("Recover before append");
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    out.write(revision);
    out.writeInt(deletes.size());
    for (long id : new TreeSet<>(deletes)) {
      if (id <= 0 || delta.documents().containsKey(id)) throw new IOException("Invalid tombstone");
      out.writeLong(id);
    }
    out.write(SegmentCodec.encode(delta));
    byte[] record = bytes.toByteArray();
    if (expectedRevision.isPresent()
        && !expectedRevision.get().equals(HexFormat.of().formatHex(SegmentCodec.digest(record))))
      throw new IllegalArgumentException("Follower record digest mismatch");
    publish(delta.generation(), REDO, record);
  }

  public record Change(
      long generation, String parent, String revision, List<Document> upserts, Set<Long> deletes) {}

  /** A follower can only advance one verified link from its current revision. */
  public synchronized Optional<Change> next(long after, String parent, Analyzer analyzer)
      throws IOException {
    ensureOpen();
    if (after < 0 || after > head) throw new IllegalStateException("Invalid follower position");
    if (after == head) {
      if (!parent.equals(revision())) throw new IllegalStateException("Divergent follower");
      return Optional.empty();
    }
    long n = after + 1;
    if (!Files.exists(marker(n))) throw new IllegalStateException("Log compacted");
    Marker m = readMarker(n);
    if (m.type() != REDO) throw new IllegalStateException("Checkpoint requires bootstrap");
    Path file = data(n, REDO);
    if (Files.size(file) > MAX_BYTES) throw new IOException("Invalid segment size");
    byte[] bytes = Files.readAllBytes(file);
    if (!Arrays.equals(m.digest(), SegmentCodec.digest(bytes)))
      throw new IOException("Damaged log");
    try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      if (!parent.equals(HexFormat.of().formatHex(in.readNBytes(32))))
        throw new IllegalStateException("Divergent follower");
      int count = in.readInt();
      var deletes = new HashSet<Long>();
      for (int i = 0; i < count; i++) deletes.add(in.readLong());
      var delta = SegmentCodec.decode(in.readAllBytes(), analyzer);
      return Optional.of(
          new Change(
              n,
              parent,
              HexFormat.of().formatHex(m.digest()),
              List.copyOf(delta.documents().values()),
              Set.copyOf(deletes)));
    }
  }

  /** Compatibility path for standalone full snapshot imports. */
  public synchronized void commit(IndexSnapshot snapshot) throws IOException {
    ensureOpen();
    if (snapshot.generation() <= 0 || snapshot.generation() <= latest())
      throw new IOException("Generation must increase");
    publish(snapshot.generation(), FULL, SegmentCodec.encode(snapshot));
  }

  private void publish(long generation, int type, byte[] bytes) throws IOException {
    if (bytes.length > MAX_BYTES) throw new IOException("Segment exceeds 256 MiB");
    Path commit = marker(generation);
    if (type != CHECKPOINT && Files.exists(commit)) throw new IOException("Already committed");
    writeForced(data(generation, type), bytes, Stage.SEGMENT_MID_WRITE);
    fault.at(Stage.SEGMENT_FORCED);
    byte[] digest = SegmentCodec.digest(bytes);
    byte[] manifest = ByteBuffer.allocate(44).putInt(type).putLong(generation).put(digest).array();
    Path pending = directory.resolve("pending-" + generation + ".manifest");
    writeForced(pending, manifest, Stage.MANIFEST_MID_WRITE);
    fault.at(Stage.MANIFEST_FORCED);
    // Make data names durable before a commit can point to them.
    forceDirectory(directory);
    fault.at(Stage.DATA_DIRECTORY_FORCED);
    Files.move(
        pending, commit, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    fault.at(Stage.MANIFEST_RENAMED);
    forceDirectory(directory);
    head = generation;
    if (type != CHECKPOINT) revision = digest;
    fault.at(Stage.COMMIT_PUBLISHED);
  }

  private void writeForced(Path path, byte[] bytes, Stage midpoint) throws IOException {
    try (var channel =
        FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      var prefix = ByteBuffer.wrap(bytes, 0, bytes.length / 2);
      while (prefix.hasRemaining()) channel.write(prefix);
      fault.at(midpoint);
      var buffer = ByteBuffer.wrap(bytes, bytes.length / 2, bytes.length - bytes.length / 2);
      while (buffer.hasRemaining()) channel.write(buffer);
      channel.force(true);
    }
  }

  private void ensureOpen() throws IOException {
    if (closed) throw new IOException("Store closed");
  }

  /** Publish a verified checkpoint before reclaiming earlier log records. */
  public synchronized void compact(Analyzer analyzer, Runnable afterManifestRemoval)
      throws IOException {
    IndexSnapshot live =
        recover(analyzer); // Verify the newest generation before deleting anything.
    if (live.generation() == 0) return;
    if (readMarker(head).type() == REDO) {
      var bytes = new ByteArrayOutputStream();
      bytes.write(revision);
      bytes.write(SegmentCodec.encode(live));
      publish(head, CHECKPOINT, bytes.toByteArray());
    }
    try (var files = Files.newDirectoryStream(directory, "checkpoint-*.sfx")) {
      for (Path file : files) if (!file.equals(data(head, CHECKPOINT))) Files.delete(file);
    }
    try (var files = Files.newDirectoryStream(directory, "commit-*.manifest")) {
      for (Path file : files) {
        long generation =
            Long.parseLong(
                file.getFileName()
                    .toString()
                    .substring(7, file.getFileName().toString().length() - 9));
        if (generation < live.generation()) {
          Files.delete(file); // Remove old publication before its data; latest remains intact.
          afterManifestRemoval.run();
        }
      }
    }
    forceDirectory(directory);
    try (var files = Files.newDirectoryStream(directory, "segment-*.sfx")) {
      for (Path file : files) {
        String name = file.getFileName().toString();
        long generation;
        try {
          generation = Long.parseLong(name.substring(8, name.length() - 4));
        } catch (NumberFormatException ex) {
          throw new IOException("Invalid segment name", ex);
        }
        if (generation != live.generation()) Files.delete(file);
      }
    }
    try (var files = Files.newDirectoryStream(directory, "pending-*.manifest")) {
      for (Path file : files) Files.delete(file);
    }
    forceDirectory(directory);
  }

  @Override
  public synchronized void close() throws IOException {
    if (!closed) {
      closed = true;
      try {
        lock.release();
      } finally {
        lockChannel.close();
      }
    }
  }
}
