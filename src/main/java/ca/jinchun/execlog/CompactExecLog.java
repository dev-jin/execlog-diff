package ca.jinchun.execlog;

import com.github.luben.zstd.ZstdInputStream;
import com.google.common.hash.HashCode;
import com.google.common.hash.HashFunction;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.devtools.build.lib.exec.Protos.ExecLogEntry;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.TreeMap;
import java.util.stream.IntStream;
import javax.annotation.Nullable;

/**
 * An in-memory index of an execution log in the compact format.
 *
 * <p>Unlike {@code SpawnLogReconstructor}, this keeps input sets in their nested form instead of
 * expanding them for every spawn, so memory use grows with the size of the log and not with the
 * number of spawns times the size of their inputs.
 */
final class CompactExecLog {
  private static final byte[] ZSTD_MAGIC = {0x28, (byte) 0xb5, 0x2f, (byte) 0xfd};
  private static final HashFunction HASH_FUNCTION = Hashing.murmur3_128();
  private static final int[] NO_CHILDREN = {};

  /** A file, directory, symlink, runfiles tree or set that other entries reference by ID. */
  static final class Node {
    /** The exec path, or null for a set. */
    @Nullable final String path;

    /**
     * Stands in for the contents at {@link #path}, or null for a set. Only meaningful when compared
     * to the digest of the same path in another log.
     */
    @Nullable final String digest;

    /** IDs of the entries nested in this one. Always smaller than the ID of this entry. */
    final int[] children;

    /** Identifies the paths at or below this entry, regardless of their contents. */
    final HashCode pathHash;

    private Node(
        @Nullable String path, @Nullable String digest, int[] children, HashCode pathHash) {
      this.path = path;
      this.digest = digest;
      this.children = children;
      this.pathHash = pathHash;
    }
  }

  /** An executed spawn. */
  static final class SpawnInfo {
    final ExecLogEntry.Spawn proto;

    /** Identifies the spawn across logs of the same build. */
    final String key;

    private SpawnInfo(ExecLogEntry.Spawn proto, String key) {
      this.proto = proto;
      this.key = key;
    }

    @Override
    public String toString() {
      return proto.getTargetLabel().isEmpty() ? key : key + " [" + proto.getTargetLabel() + "]";
    }
  }

  // Indexed by ID. IDs start at 1.
  private final ArrayList<Node> nodes = new ArrayList<>();
  private final ArrayList<SpawnInfo> spawns = new ArrayList<>();
  private final HashMap<String, String> digests = new HashMap<>();
  private final HashMap<String, Integer> producers = new HashMap<>();
  private final HashMap<String, String> symlinkActions = new HashMap<>();

  private CompactExecLog() {
    nodes.add(null);
  }

  /** Reads the log at the given path. */
  static CompactExecLog read(Path path) throws IOException {
    try (InputStream in = new BufferedInputStream(Files.newInputStream(path))) {
      in.mark(ZSTD_MAGIC.length);
      byte[] magic = in.readNBytes(ZSTD_MAGIC.length);
      in.reset();
      if (!Arrays.equals(magic, ZSTD_MAGIC)) {
        throw new IOException(
            "%s is not an execution log in the compact format (--execution_log_compact_file)"
                .formatted(path));
      }
      return read(in);
    }
  }

  /** Reads a log from a zstd-compressed stream of {@link ExecLogEntry} messages. */
  static CompactExecLog read(InputStream in) throws IOException {
    CompactExecLog log = new CompactExecLog();
    try (ZstdInputStream zstdIn = new ZstdInputStream(in)) {
      new Reader(log).read(zstdIn);
    }
    return log;
  }

  /** Returns the spawns in the order in which they were logged. */
  ArrayList<SpawnInfo> spawns() {
    return spawns;
  }

  Node node(int id) throws IOException {
    Node node = id > 0 && id < nodes.size() ? nodes.get(id) : null;
    if (node == null) {
      throw new IOException("referenced entry %d is missing".formatted(id));
    }
    return node;
  }

  int nodeCount() {
    return nodes.size();
  }

  /** Returns the digest of the given path, or null if the path does not occur in the log. */
  @Nullable
  String digest(String path) {
    return digests.get(path);
  }

  /**
   * Returns the index of the spawn that produced the given path or a directory containing it, or -1
   * if there is none.
   */
  int producer(String path) {
    String candidate = path;
    while (true) {
      Integer producer = producers.get(candidate);
      if (producer != null) {
        return producer;
      }
      int slash = candidate.lastIndexOf('/');
      if (slash <= 0) {
        return -1;
      }
      candidate = candidate.substring(0, slash);
    }
  }

  /** Returns the path that a symlink action made the given path point to, or null. */
  @Nullable
  String symlinkActionTarget(String path) {
    return symlinkActions.get(path);
  }

  /** Returns the paths at or below the given entry. An ID of 0 denotes the empty set. */
  HashSet<String> flatten(int id) throws IOException {
    HashSet<String> paths = new HashSet<>();
    if (id == 0) {
      return paths;
    }
    HashSet<Integer> visited = new HashSet<>();
    ArrayDeque<Integer> toVisit = new ArrayDeque<>();
    visited.add(id);
    toVisit.push(id);
    while (!toVisit.isEmpty()) {
      Node node = node(toVisit.pop());
      if (node.path != null) {
        paths.add(node.path);
      }
      for (int child : node.children) {
        if (visited.add(child)) {
          toVisit.push(child);
        }
      }
    }
    return paths;
  }

  private static final class Reader {
    private final CompactExecLog log;
    // Indexed by ID. Only needed to derive the digests of directories and runfiles trees.
    private final ArrayList<HashCode> contentHashes = new ArrayList<>();
    private final HashMap<String, Integer> keyCounts = new HashMap<>();

    Reader(CompactExecLog log) {
      this.log = log;
      contentHashes.add(null);
    }

    void read(InputStream in) throws IOException {
      ExecLogEntry entry;
      while ((entry = ExecLogEntry.parseDelimitedFrom(in)) != null) {
        int id = entry.getId();
        switch (entry.getTypeCase()) {
          case INVOCATION -> {}
          case FILE -> addLeaf(id, entry.getFile().getPath(), digest(entry.getFile()));
          case DIRECTORY -> addDirectory(id, entry.getDirectory());
          case UNRESOLVED_SYMLINK ->
              addLeaf(
                  id,
                  entry.getUnresolvedSymlink().getPath(),
                  "-> " + entry.getUnresolvedSymlink().getTargetPath());
          case INPUT_SET -> addInputSet(id, entry.getInputSet());
          case SYMLINK_ENTRY_SET -> addSymlinkEntrySet(id, entry.getSymlinkEntrySet());
          case RUNFILES_TREE -> addRunfilesTree(id, entry.getRunfilesTree());
          case SPAWN -> addSpawn(entry.getSpawn());
          case SYMLINK_ACTION ->
              log.symlinkActions.put(
                  entry.getSymlinkAction().getOutputPath(),
                  entry.getSymlinkAction().getInputPath());
          default ->
              throw new IOException(
                  "unknown entry type %d".formatted(entry.getTypeCase().getNumber()));
        }
      }
    }

    private void addLeaf(int id, String path, String digest) throws IOException {
      Hasher contents = HASH_FUNCTION.newHasher();
      putString(contents, path);
      putString(contents, digest);
      log.digests.put(path, digest);
      add(id, new Node(path, digest, NO_CHILDREN, hashPath(path)), contents.hash());
    }

    private void addDirectory(int id, ExecLogEntry.Directory dir) throws IOException {
      Hasher contents = HASH_FUNCTION.newHasher();
      for (ExecLogEntry.File file : dir.getFilesList()) {
        String digest = digest(file);
        putString(contents, file.getPath());
        putString(contents, digest);
        // A spawn may also consume a file in the directory without consuming the directory.
        log.digests.put(dir.getPath() + "/" + file.getPath(), digest);
      }
      addLeaf(id, dir.getPath(), contents.hash().toString());
    }

    private void addInputSet(int id, ExecLogEntry.InputSet set) throws IOException {
      int[] children =
          IntStream.concat(
                  set.getInputIdsList().stream().mapToInt(Integer::intValue),
                  set.getTransitiveSetIdsList().stream().mapToInt(Integer::intValue))
              .toArray();
      Hasher paths = HASH_FUNCTION.newHasher().putInt(set.getInputIdsCount());
      Hasher contents = HASH_FUNCTION.newHasher().putInt(set.getInputIdsCount());
      addComposite(id, /* path= */ null, children, paths, contents);
    }

    private void addSymlinkEntrySet(int id, ExecLogEntry.SymlinkEntrySet set) throws IOException {
      // Sort the entries, as the iteration order of a proto map is unspecified.
      TreeMap<String, Integer> entries = new TreeMap<>(set.getDirectEntriesMap());
      int[] children =
          IntStream.concat(
                  entries.values().stream().mapToInt(Integer::intValue),
                  set.getTransitiveSetIdsList().stream().mapToInt(Integer::intValue))
              .toArray();
      Hasher paths = HASH_FUNCTION.newHasher().putInt(entries.size());
      Hasher contents = HASH_FUNCTION.newHasher().putInt(entries.size());
      for (String relativePath : entries.keySet()) {
        putString(paths, relativePath);
        putString(contents, relativePath);
      }
      addComposite(id, /* path= */ null, children, paths, contents);
    }

    private void addRunfilesTree(int id, ExecLogEntry.RunfilesTree tree) throws IOException {
      Hasher paths = HASH_FUNCTION.newHasher();
      Hasher contents = HASH_FUNCTION.newHasher();
      for (Hasher hasher : new Hasher[] {paths, contents}) {
        putString(hasher, tree.getPath());
        hasher
            .putBoolean(tree.getInputSetId() != 0)
            .putBoolean(tree.getSymlinksId() != 0)
            .putBoolean(tree.getRootSymlinksId() != 0)
            .putInt(tree.getEmptyFilesCount());
        for (String emptyFile : tree.getEmptyFilesList()) {
          putString(hasher, emptyFile);
        }
      }
      putString(contents, digest(tree.getRepoMappingManifest()));
      int[] children =
          IntStream.of(tree.getInputSetId(), tree.getSymlinksId(), tree.getRootSymlinksId())
              .filter(child -> child != 0)
              .toArray();
      addComposite(id, tree.getPath(), children, paths, contents);
    }

    /**
     * Adds an entry with children. The hashers must already cover everything that distinguishes the
     * entry other than its children.
     */
    private void addComposite(
        int id, @Nullable String path, int[] children, Hasher paths, Hasher contents)
        throws IOException {
      for (int child : children) {
        paths.putBytes(log.node(child).pathHash.asBytes());
        contents.putBytes(contentHashes.get(child).asBytes());
      }
      HashCode contentHash = contents.hash();
      String digest = null;
      if (path != null) {
        digest = contentHash.toString();
        log.digests.put(path, digest);
      }
      add(id, new Node(path, digest, children, paths.hash()), contentHash);
    }

    private void add(int id, Node node, HashCode contentHash) throws IOException {
      if (id == 0) {
        // The entry can't be referenced.
        return;
      }
      // Bazel emits consecutive non-zero IDs.
      if (id != log.nodes.size()) {
        throw new IOException(
            "ids must be consecutive, got %d after %d".formatted(id, log.nodes.size() - 1));
      }
      log.nodes.add(node);
      contentHashes.add(contentHash);
    }

    private void addSpawn(ExecLogEntry.Spawn spawn) throws IOException {
      int index = log.spawns.size();
      String firstOutput = null;
      for (ExecLogEntry.Output output : spawn.getOutputsList()) {
        String path =
            switch (output.getTypeCase()) {
              case OUTPUT_ID -> {
                String outputPath = log.node(output.getOutputId()).path;
                if (outputPath == null) {
                  throw new IOException(
                      "entry %d is not an output".formatted(output.getOutputId()));
                }
                log.producers.put(outputPath, index);
                yield outputPath;
              }
              case INVALID_OUTPUT_PATH -> output.getInvalidOutputPath();
              default ->
                  throw new IOException(
                      "unknown output type %d".formatted(output.getTypeCase().getNumber()));
            };
        if (firstOutput == null || path.compareTo(firstOutput) < 0) {
          firstOutput = path;
        }
      }
      // Like ExecLogParser, match spawns across logs by their first output. The mnemonic tells
      // apart the spawns of a test action, and the count those of repeated attempts.
      String key =
          spawn.getMnemonic() + " " + (firstOutput != null ? firstOutput : spawn.getTargetLabel());
      int count = keyCounts.merge(key, 1, Integer::sum);
      if (count > 1) {
        key += " #" + count;
      }
      log.spawns.add(new SpawnInfo(spawn, key));
    }

    private static String digest(ExecLogEntry.File file) {
      return file.hasDigest()
          ? file.getDigest().getHash() + "/" + file.getDigest().getSizeBytes()
          : "";
    }

    private static HashCode hashPath(String path) {
      Hasher hasher = HASH_FUNCTION.newHasher();
      putString(hasher, path);
      return hasher.hash();
    }

    private static void putString(Hasher hasher, String s) {
      hasher.putInt(s.length()).putUnencodedChars(s);
    }
  }
}
