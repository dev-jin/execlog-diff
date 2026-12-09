package ca.jinchun.execlog;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Sets;
import com.google.common.hash.HashCode;
import ca.jinchun.execlog.CompactExecLog.Node;
import ca.jinchun.execlog.CompactExecLog.SpawnInfo;
import com.google.devtools.build.lib.exec.Protos.EnvironmentVariable;
import com.google.devtools.build.lib.exec.Protos.ExecLogEntry;
import com.google.devtools.build.lib.exec.Protos.Platform;
import com.google.protobuf.Duration;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * A tool that compares two execution logs of the same build and reports why spawns differ.
 *
 * <p>A spawn that differs in its arguments, environment or inputs usually produces different
 * outputs, which in turn makes every spawn that consumes them differ. Instead of listing each
 * difference, the tool traces the differences back to the ones that aren't explained by another
 * spawn, and reports how many spawns each of them affects.
 */
public final class ExecLogDiffer {
  private ExecLogDiffer() {}

  /** The way in which a cause makes spawns differ. */
  enum Kind {
    ARGS("arguments"),
    ENV("environment"),
    PLATFORM("platform"),
    TIMEOUT("timeout"),
    /** Paths were added to or removed from the inputs of a spawn. */
    INPUTS("inputs"),
    /** The contents of a file that no spawn in the log produces have changed. */
    FILE("file"),
    /** A spawn with the same command and inputs produced different outputs. */
    NONDETERMINISTIC("nondeterministic spawn"),
    /** A file was produced by a spawn that has no counterpart in the other log. */
    UNMATCHED("unmatched spawns"),
    UNKNOWN("unknown");

    private final String label;

    Kind(String label) {
      this.label = label;
    }
  }

  /** A difference between the logs that isn't a consequence of a difference in another spawn. */
  static final class Cause {
    private final Kind kind;
    private final String description;

    Cause(Kind kind, String description) {
      this.kind = kind;
      this.description = description;
    }

    Kind kind() {
      return kind;
    }

    String description() {
      return description;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof Cause)) {
        return false;
      }
      Cause that = (Cause) o;
      return kind == that.kind && description.equals(that.description);
    }

    @Override
    public int hashCode() {
      return Objects.hash(kind, description);
    }

    @Override
    public String toString() {
      return kind.label + ": " + description;
    }
  }

  /** The effect of a cause. */
  static final class CauseStats {
    private final Cause cause;
    private final int spawns;
    private final long millis;
    private final String firstSpawn;

    /**
     * @param spawns the number of matched spawns that differ because of the cause, either directly
     *     or through their inputs
     * @param millis the total time these spawns took in the second log
     * @param firstSpawn the first of these spawns in the second log
     */
    CauseStats(Cause cause, int spawns, long millis, String firstSpawn) {
      this.cause = cause;
      this.spawns = spawns;
      this.millis = millis;
      this.firstSpawn = firstSpawn;
    }

    Cause cause() {
      return cause;
    }

    int spawns() {
      return spawns;
    }

    long millis() {
      return millis;
    }

    String firstSpawn() {
      return firstSpawn;
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof CauseStats)) {
        return false;
      }
      CauseStats that = (CauseStats) o;
      return cause.equals(that.cause)
          && spawns == that.spawns
          && millis == that.millis
          && Objects.equals(firstSpawn, that.firstSpawn);
    }

    @Override
    public int hashCode() {
      return Objects.hash(cause, spawns, millis, firstSpawn);
    }

    @Override
    public String toString() {
      return cause + " (" + spawns + " spawns, " + millis + " ms, first: " + firstSpawn + ")";
    }
  }

  /** The result of comparing two logs. */
  static final class Result {
    private final int spawnsBefore;
    private final int spawnsAfter;
    private final int identical;
    private final int different;
    private final int onlyBefore;
    private final int onlyAfter;
    private final ImmutableList<CauseStats> causes;

    /**
     * @param identical the number of matched spawns that are the same in both logs
     * @param different the number of matched spawns that differ
     * @param causes the causes for the differing spawns, most consequential first
     */
    Result(
        int spawnsBefore,
        int spawnsAfter,
        int identical,
        int different,
        int onlyBefore,
        int onlyAfter,
        ImmutableList<CauseStats> causes) {
      this.spawnsBefore = spawnsBefore;
      this.spawnsAfter = spawnsAfter;
      this.identical = identical;
      this.different = different;
      this.onlyBefore = onlyBefore;
      this.onlyAfter = onlyAfter;
      this.causes = causes;
    }

    int spawnsBefore() {
      return spawnsBefore;
    }

    int spawnsAfter() {
      return spawnsAfter;
    }

    int identical() {
      return identical;
    }

    int different() {
      return different;
    }

    int onlyBefore() {
      return onlyBefore;
    }

    int onlyAfter() {
      return onlyAfter;
    }

    ImmutableList<CauseStats> causes() {
      return causes;
    }
  }

  static Result diff(CompactExecLog before, CompactExecLog after) throws IOException {
    return new Differ(before, after).run();
  }

  private static final class Differ {
    // Sets of causes are shared between spawns and entries and must not be modified.
    private static final BitSet NO_CAUSES = new BitSet();
    private static final HashCode EMPTY_SET_HASH = HashCode.fromLong(0);
    private static final int MAX_SYMLINK_ACTIONS = 16;
    private static final int MAX_ARGS_LENGTH = 200;
    private static final int MAX_INPUTS_SHOWN = 3;

    private static final class Stats {
      final Cause cause;
      final BitSet only = new BitSet();
      int spawns;
      long millis;
      @Nullable String firstSpawn;

      Stats(Cause cause, int id) {
        this.cause = cause;
        only.set(id);
      }
    }

    private final CompactExecLog before;
    private final CompactExecLog after;
    private final HashMap<Cause, Integer> causeIds = new HashMap<>();
    // Indexed by cause ID.
    private final ArrayList<Stats> stats = new ArrayList<>();
    // The causes that make the contents of an entry in the second log differ, indexed by entry ID.
    // Null if not yet computed.
    private final BitSet[] nodeCauses;
    // The causes that make a spawn in the second log differ, indexed by position in the log. Null
    // if not yet computed.
    private final BitSet[] spawnCauses;

    Differ(CompactExecLog before, CompactExecLog after) {
      this.before = before;
      this.after = after;
      this.nodeCauses = new BitSet[after.nodeCount()];
      this.spawnCauses = new BitSet[after.spawns().size()];
    }

    Result run() throws IOException {
      HashMap<String, SpawnInfo> unmatched = new HashMap<>();
      for (SpawnInfo spawn : before.spawns()) {
        unmatched.put(spawn.key, spawn);
      }
      int identical = 0;
      int different = 0;
      int onlyAfter = 0;
      // A spawn is logged after the spawns whose outputs it consumes, so by the time a spawn is
      // visited, the causes of its inputs are known.
      for (int i = 0; i < after.spawns().size(); i++) {
        SpawnInfo spawn = after.spawns().get(i);
        SpawnInfo counterpart = unmatched.remove(spawn.key);
        if (counterpart == null) {
          onlyAfter++;
          spawnCauses[i] =
              only(
                  new Cause(
                      Kind.UNMATCHED, "outputs of spawns that only exist in one log"));
          continue;
        }
        BitSet causes = causes(counterpart, spawn);
        spawnCauses[i] = causes;
        if (causes.isEmpty()) {
          identical++;
          continue;
        }
        different++;
        long millis = toMillis(spawn.proto);
        for (int id = causes.nextSetBit(0); id >= 0; id = causes.nextSetBit(id + 1)) {
          Stats s = stats.get(id);
          s.spawns++;
          s.millis += millis;
          if (s.firstSpawn == null) {
            s.firstSpawn = spawn.toString();
          }
        }
      }
      ImmutableList<CauseStats> sorted =
          stats.stream()
              .filter(s -> s.spawns > 0)
              .sorted(
                  Comparator.comparingInt((Stats s) -> s.spawns)
                      .thenComparingLong(s -> s.millis)
                      .reversed()
                      .thenComparing(s -> s.cause.description()))
              .map(s -> new CauseStats(s.cause, s.spawns, s.millis, s.firstSpawn))
              .collect(toImmutableList());
      return new Result(
          before.spawns().size(),
          after.spawns().size(),
          identical,
          different,
          unmatched.size(),
          onlyAfter,
          sorted);
    }

    /** Returns the causes that make the given matched spawns differ. */
    private BitSet causes(SpawnInfo spawnBefore, SpawnInfo spawnAfter) throws IOException {
      ExecLogEntry.Spawn a = spawnBefore.proto;
      ExecLogEntry.Spawn b = spawnAfter.proto;
      // The digest is only logged when a disk or remote cache is in use.
      boolean haveDigests = a.hasDigest() && b.hasDigest();
      BitSet causes = NO_CAUSES;
      if (!haveDigests || !a.getDigest().equals(b.getDigest())) {
        causes = union(directCauses(a, b), causesBelow(b.getInputSetId()));
        if (causes.isEmpty() && haveDigests) {
          causes =
              only(
                  new Cause(
                      Kind.UNKNOWN, "the action digest differs, but no compared field does"));
        }
      }
      if (causes.isEmpty() && !outputs(before, a).equals(outputs(after, b))) {
        causes = only(new Cause(Kind.NONDETERMINISTIC, spawnAfter.toString()));
      }
      return causes;
    }

    /** Returns the causes that originate in the given spawn as opposed to in its inputs. */
    private BitSet directCauses(ExecLogEntry.Spawn a, ExecLogEntry.Spawn b) throws IOException {
      BitSet causes = new BitSet();
      if (!a.getArgsList().equals(b.getArgsList())) {
        causes.set(id(new Cause(Kind.ARGS, describeArgs(a.getArgsList(), b.getArgsList()))));
      }
      addCauses(causes, Kind.ENV, env(a), env(b));
      addCauses(causes, Kind.PLATFORM, platform(a), platform(b));
      if (a.getTimeoutMillis() != b.getTimeoutMillis()) {
        causes.set(
            id(
                new Cause(
                    Kind.TIMEOUT,
                    a.getTimeoutMillis() + " ms -> " + b.getTimeoutMillis() + " ms")));
      }
      if (!pathHash(before, a.getInputSetId()).equals(pathHash(after, b.getInputSetId()))) {
        // Input sets aren't canonical, so the hashes may differ even though the paths don't.
        Set<String> pathsBefore = before.flatten(a.getInputSetId());
        Set<String> pathsAfter = after.flatten(b.getInputSetId());
        ImmutableList<String> added =
            ImmutableList.sortedCopyOf(Sets.difference(pathsAfter, pathsBefore));
        ImmutableList<String> removed =
            ImmutableList.sortedCopyOf(Sets.difference(pathsBefore, pathsAfter));
        if (!added.isEmpty() || !removed.isEmpty()) {
          causes.set(id(new Cause(Kind.INPUTS, describeInputs(added, removed))));
        }
      }
      return causes;
    }

    private void addCauses(BitSet causes, Kind kind, Map<String, String> a, Map<String, String> b) {
      for (String name : Sets.union(a.keySet(), b.keySet())) {
        String valueBefore = a.get(name);
        String valueAfter = b.get(name);
        if (!Objects.equals(valueBefore, valueAfter)) {
          String description = name + ": " + quote(valueBefore) + " -> " + quote(valueAfter);
          causes.set(id(new Cause(kind, description)));
        }
      }
    }

    /**
     * Returns the causes that make the contents of the given entry of the second log, or of an
     * entry below it, differ from the first log.
     */
    private BitSet causesBelow(int root) throws IOException {
      if (root == 0) {
        return NO_CAUSES;
      }
      if (nodeCauses[root] != null) {
        return nodeCauses[root];
      }
      ArrayList<Integer> pending = new ArrayList<>();
      HashSet<Integer> seen = new HashSet<>();
      ArrayDeque<Integer> toVisit = new ArrayDeque<>();
      seen.add(root);
      toVisit.push(root);
      while (!toVisit.isEmpty()) {
        int id = toVisit.pop();
        pending.add(id);
        for (int child : after.node(id).children) {
          if (nodeCauses[child] == null && seen.add(child)) {
            toVisit.push(child);
          }
        }
      }
      // An entry only references entries with smaller IDs, so this visits children first.
      Collections.sort(pending);
      for (int id : pending) {
        Node node = after.node(id);
        BitSet causes = NO_CAUSES;
        for (int child : node.children) {
          causes = union(causes, nodeCauses[child]);
        }
        // For a runfiles tree, which has both a path and children, prefer the more specific causes
        // of the children.
        if (causes.isEmpty() && node.path != null && changed(node)) {
          causes = changedPathCauses(node.path);
        }
        nodeCauses[id] = causes;
      }
      return nodeCauses[root];
    }

    private boolean changed(Node node) {
      String digestBefore = before.digest(node.path);
      // A path that only occurs in one log is reported as an added or removed input instead.
      return digestBefore != null && !digestBefore.equals(node.digest);
    }

    private BitSet changedPathCauses(String path) {
      String current = path;
      for (int i = 0; i < MAX_SYMLINK_ACTIONS; i++) {
        int producer = after.producer(current);
        if (producer >= 0) {
          BitSet causes = spawnCauses[producer];
          if (causes != null && !causes.isEmpty()) {
            return causes;
          }
          break;
        }
        String target = after.symlinkActionTarget(current);
        if (target == null) {
          break;
        }
        current = target;
      }
      return only(new Cause(Kind.FILE, current));
    }

    private int id(Cause cause) {
      Integer id = causeIds.get(cause);
      if (id == null) {
        id = stats.size();
        causeIds.put(cause, id);
        stats.add(new Stats(cause, id));
      }
      return id;
    }

    private BitSet only(Cause cause) {
      return stats.get(id(cause)).only;
    }

    private static BitSet union(BitSet a, BitSet b) {
      if (b.isEmpty() || a.equals(b)) {
        return a;
      }
      if (a.isEmpty()) {
        return b;
      }
      BitSet union = (BitSet) a.clone();
      union.or(b);
      return union;
    }

    private static HashCode pathHash(CompactExecLog log, int inputSetId) throws IOException {
      return inputSetId == 0 ? EMPTY_SET_HASH : log.node(inputSetId).pathHash;
    }

    private static TreeMap<String, String> outputs(CompactExecLog log, ExecLogEntry.Spawn spawn)
        throws IOException {
      TreeMap<String, String> outputs = new TreeMap<>();
      for (ExecLogEntry.Output output : spawn.getOutputsList()) {
        switch (output.getTypeCase()) {
          case OUTPUT_ID:
            Node node = log.node(output.getOutputId());
            outputs.put(node.path, node.digest);
            break;
          case INVALID_OUTPUT_PATH:
            outputs.put(output.getInvalidOutputPath(), "(missing)");
            break;
          default:
            break;
        }
      }
      return outputs;
    }

    private static TreeMap<String, String> env(ExecLogEntry.Spawn spawn) {
      TreeMap<String, String> env = new TreeMap<>();
      for (EnvironmentVariable variable : spawn.getEnvVarsList()) {
        env.put(variable.getName(), variable.getValue());
      }
      return env;
    }

    private static TreeMap<String, String> platform(ExecLogEntry.Spawn spawn) {
      TreeMap<String, String> properties = new TreeMap<>();
      for (Platform.Property property : spawn.getPlatform().getPropertiesList()) {
        properties.put(property.getName(), property.getValue());
      }
      return properties;
    }

    private static long toMillis(ExecLogEntry.Spawn spawn) {
      Duration totalTime = spawn.getMetrics().getTotalTime();
      return totalTime.getSeconds() * 1000 + totalTime.getNanos() / 1_000_000;
    }

    /** Describes the arguments that differ, leaving out the common prefix and suffix. */
    private static String describeArgs(List<String> a, List<String> b) {
      int prefix = 0;
      while (prefix < a.size() && prefix < b.size() && a.get(prefix).equals(b.get(prefix))) {
        prefix++;
      }
      int suffix = 0;
      while (suffix < a.size() - prefix
          && suffix < b.size() - prefix
          && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
        suffix++;
      }
      return abbreviate(a.subList(prefix, a.size() - suffix))
          + " -> "
          + abbreviate(b.subList(prefix, b.size() - suffix));
    }

    private static String abbreviate(List<String> args) {
      if (args.isEmpty()) {
        return "(nothing)";
      }
      String joined = String.join(" ", args);
      return joined.length() > MAX_ARGS_LENGTH
          ? joined.substring(0, MAX_ARGS_LENGTH) + "..."
          : joined;
    }

    private static String describeInputs(List<String> added, List<String> removed) {
      ArrayList<String> parts = new ArrayList<>();
      if (!added.isEmpty()) {
        parts.add(added.size() + " added (" + sample(added) + ")");
      }
      if (!removed.isEmpty()) {
        parts.add(removed.size() + " removed (" + sample(removed) + ")");
      }
      return String.join(", ", parts);
    }

    private static String sample(List<String> paths) {
      return paths.size() > MAX_INPUTS_SHOWN
          ? String.join(", ", paths.subList(0, MAX_INPUTS_SHOWN)) + ", ..."
          : String.join(", ", paths);
    }

    private static String quote(@Nullable String value) {
      return value == null ? "(unset)" : "\"" + value + "\"";
    }
  }

  /**
   * Prints a result in human-readable form.
   *
   * @param maxCauses the number of causes to print, or 0 to print all of them
   */
  static void print(Result result, PrintWriter out, int maxCauses) {
    out.printf("Spawns: %d before, %d after%n", result.spawnsBefore(), result.spawnsAfter());
    out.printf("Matched: %d identical, %d different%n", result.identical(), result.different());
    out.printf(
        "Unmatched: %d only before, %d only after%n", result.onlyBefore(), result.onlyAfter());
    if (result.causes().isEmpty()) {
      return;
    }
    out.println();
    out.println("Causes, by the number of matched spawns that differ because of them:");
    int printed = 0;
    for (CauseStats stats : result.causes()) {
      if (maxCauses > 0 && printed == maxCauses) {
        out.println();
        out.printf("... and %d more%n", result.causes().size() - printed);
        break;
      }
      printed++;
      out.println();
      out.printf("%d. %s: %s%n", printed, stats.cause().kind().label, stats.cause().description());
      out.printf(
          "   %d spawns taking %s, first: %s%n",
          stats.spawns(), formatDuration(stats.millis()), stats.firstSpawn());
    }
  }

  private static String formatDuration(long millis) {
    long seconds = millis / 1000;
    if (seconds >= 3600) {
      return String.format("%dh%02dm", seconds / 3600, seconds % 3600 / 60);
    }
    if (seconds >= 60) {
      return String.format("%dm%02ds", seconds / 60, seconds % 60);
    }
    return String.format("%d.%03ds", seconds, millis % 1000);
  }

  public static void main(String[] args) throws Exception {
    DifferOptions options;
    try {
      options = DifferOptions.parse(args);
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage());
      System.err.println();
      System.err.print(DifferOptions.USAGE);
      System.exit(1);
      return;
    }
    if (options.help()) {
      System.out.print(DifferOptions.USAGE);
      return;
    }

    Result result;
    try {
      result =
          diff(
              CompactExecLog.read(Path.of(options.logPaths().get(0))),
              CompactExecLog.read(Path.of(options.logPaths().get(1))));
    } catch (IOException e) {
      System.err.println("Failed to read the logs: " + e.getMessage());
      System.exit(1);
      return;
    }

    try (PrintWriter out =
        new PrintWriter(
            options.outputPath() == null
                ? new BufferedWriter(new OutputStreamWriter(System.out, UTF_8))
                : Files.newBufferedWriter(Path.of(options.outputPath()), UTF_8))) {
      print(result, out, options.maxCauses());
    }
  }
}
