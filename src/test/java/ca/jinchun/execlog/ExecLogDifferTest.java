package ca.jinchun.execlog;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.github.luben.zstd.ZstdOutputStream;
import ca.jinchun.execlog.ExecLogDiffer.Cause;
import ca.jinchun.execlog.ExecLogDiffer.CauseStats;
import ca.jinchun.execlog.ExecLogDiffer.Kind;
import ca.jinchun.execlog.ExecLogDiffer.Result;
import com.google.devtools.build.lib.exec.Protos.Digest;
import com.google.devtools.build.lib.exec.Protos.EnvironmentVariable;
import com.google.devtools.build.lib.exec.Protos.ExecLogEntry;
import com.google.devtools.build.lib.exec.Protos.SpawnMetrics;
import com.google.protobuf.Duration;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ExecLogDiffer}. */
@RunWith(JUnit4.class)
public final class ExecLogDifferTest {
  private static final String COMPILE = "Compile out/a.o [//:a]";

  /** Builds an execution log in the compact format. */
  private static final class Log {
    private final ArrayList<ExecLogEntry> entries = new ArrayList<>();
    private int nextId = 1;

    Log() {
      entries.add(
          ExecLogEntry.newBuilder()
              .setInvocation(ExecLogEntry.Invocation.newBuilder().setHashFunctionName("SHA256"))
              .build());
    }

    int file(String path, String hash) {
      return add(ExecLogEntry.newBuilder().setFile(fileEntry(path, hash)));
    }

    int directory(String path, String fileName, String fileHash) {
      return add(
          ExecLogEntry.newBuilder()
              .setDirectory(
                  ExecLogEntry.Directory.newBuilder()
                      .setPath(path)
                      .addFiles(fileEntry(fileName, fileHash))));
    }

    int inputSet(List<Integer> inputIds, List<Integer> transitiveSetIds) {
      return add(
          ExecLogEntry.newBuilder()
              .setInputSet(
                  ExecLogEntry.InputSet.newBuilder()
                      .addAllInputIds(inputIds)
                      .addAllTransitiveSetIds(transitiveSetIds)));
    }

    int inputSet(Integer... inputIds) {
      return inputSet(List.of(inputIds), List.of());
    }

    void symlinkAction(String inputPath, String outputPath) {
      entries.add(
          ExecLogEntry.newBuilder()
              .setSymlinkAction(
                  ExecLogEntry.SymlinkAction.newBuilder()
                      .setInputPath(inputPath)
                      .setOutputPath(outputPath))
              .build());
    }

    void spawn(ExecLogEntry.Spawn.Builder spawn) {
      entries.add(ExecLogEntry.newBuilder().setSpawn(spawn).build());
    }

    CompactExecLog build() throws IOException {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (ZstdOutputStream out = new ZstdOutputStream(bytes)) {
        for (ExecLogEntry entry : entries) {
          entry.writeDelimitedTo(out);
        }
      }
      return CompactExecLog.read(new ByteArrayInputStream(bytes.toByteArray()));
    }

    private int add(ExecLogEntry.Builder entry) {
      int id = nextId++;
      entries.add(entry.setId(id).build());
      return id;
    }

    private static ExecLogEntry.File.Builder fileEntry(String path, String hash) {
      return ExecLogEntry.File.newBuilder()
          .setPath(path)
          .setDigest(Digest.newBuilder().setHash(hash).setSizeBytes(1));
    }
  }

  /** Returns a spawn that took two seconds. */
  private static ExecLogEntry.Spawn.Builder spawn(
      String mnemonic, int inputSetId, int... outputIds) {
    ExecLogEntry.Spawn.Builder spawn =
        ExecLogEntry.Spawn.newBuilder()
            .setMnemonic(mnemonic)
            .setTargetLabel("//:a")
            .setInputSetId(inputSetId)
            .setMetrics(
                SpawnMetrics.newBuilder().setTotalTime(Duration.newBuilder().setSeconds(2)));
    for (int outputId : outputIds) {
      spawn.addOutputs(ExecLogEntry.Output.newBuilder().setOutputId(outputId));
    }
    return spawn;
  }

  /** Returns the log of a build that compiles a.cc into out/a.o and links that into out/a. */
  private static CompactExecLog compileAndLink(
      String sourceHash,
      String objectHash,
      String binaryHash,
      Consumer<ExecLogEntry.Spawn.Builder> compileModifier)
      throws IOException {
    Log log = new Log();
    int source = log.file("a.cc", sourceHash);
    int object = log.file("out/a.o", objectHash);
    ExecLogEntry.Spawn.Builder compile =
        spawn("Compile", log.inputSet(source), object).addArgs("cc").addArgs("-O2").addArgs("a.cc");
    compileModifier.accept(compile);
    log.spawn(compile);
    int binary = log.file("out/a", binaryHash);
    log.spawn(spawn("Link", log.inputSet(object), binary));
    return log.build();
  }

  private static CompactExecLog compileAndLink(
      String sourceHash, String objectHash, String binaryHash) throws IOException {
    return compileAndLink(sourceHash, objectHash, binaryHash, compile -> {});
  }

  @Test
  public void identicalLogs() throws Exception {
    Result result =
        ExecLogDiffer.diff(compileAndLink("s", "o", "b"), compileAndLink("s", "o", "b"));

    assertThat(result.spawnsBefore()).isEqualTo(2);
    assertThat(result.spawnsAfter()).isEqualTo(2);
    assertThat(result.identical()).isEqualTo(2);
    assertThat(result.different()).isEqualTo(0);
    assertThat(result.onlyBefore()).isEqualTo(0);
    assertThat(result.onlyAfter()).isEqualTo(0);
    assertThat(result.causes()).isEmpty();
  }

  @Test
  public void changedSource_isCauseForDownstreamSpawns() throws Exception {
    Result result =
        ExecLogDiffer.diff(compileAndLink("s1", "o1", "b1"), compileAndLink("s2", "o2", "b2"));

    assertThat(result.different()).isEqualTo(2);
    assertThat(result.causes())
        .containsExactly(new CauseStats(new Cause(Kind.FILE, "a.cc"), 2, 4000, COMPILE));
  }

  @Test
  public void changedSource_unchangedOutputStopsPropagation() throws Exception {
    Result result =
        ExecLogDiffer.diff(compileAndLink("s1", "o", "b"), compileAndLink("s2", "o", "b"));

    assertThat(result.identical()).isEqualTo(1);
    assertThat(result.different()).isEqualTo(1);
    assertThat(result.causes())
        .containsExactly(new CauseStats(new Cause(Kind.FILE, "a.cc"), 1, 2000, COMPILE));
  }

  @Test
  public void changedEnvironment() throws Exception {
    Result result =
        ExecLogDiffer.diff(
            compileAndLink("s", "o", "b", compile -> compile.addEnvVars(env("PATH", "/a"))),
            compileAndLink(
                "s",
                "o",
                "b",
                compile -> compile.addEnvVars(env("PATH", "/b")).addEnvVars(env("LANG", "C"))));

    assertThat(result.causes())
        .containsExactly(
            new CauseStats(new Cause(Kind.ENV, "LANG: (unset) -> \"C\""), 1, 2000, COMPILE),
            new CauseStats(new Cause(Kind.ENV, "PATH: \"/a\" -> \"/b\""), 1, 2000, COMPILE))
        .inOrder();
  }

  @Test
  public void changedArguments_omitsCommonPrefixAndSuffix() throws Exception {
    Result result =
        ExecLogDiffer.diff(
            compileAndLink("s", "o", "b"),
            compileAndLink("s", "o", "b", compile -> compile.setArgs(1, "-O3")));

    assertThat(result.causes())
        .containsExactly(new CauseStats(new Cause(Kind.ARGS, "-O2 -> -O3"), 1, 2000, COMPILE));
  }

  @Test
  public void addedArgument() throws Exception {
    Result result =
        ExecLogDiffer.diff(
            compileAndLink("s", "o", "b"),
            compileAndLink("s", "o", "b", compile -> compile.addArgs("-g")));

    assertThat(result.causes())
        .containsExactly(new CauseStats(new Cause(Kind.ARGS, "(nothing) -> -g"), 1, 2000, COMPILE));
  }

  @Test
  public void changedOutputOfUnchangedSpawn_isNondeterministic() throws Exception {
    Result result =
        ExecLogDiffer.diff(compileAndLink("s", "o1", "b1"), compileAndLink("s", "o2", "b2"));

    assertThat(result.causes())
        .containsExactly(
            new CauseStats(new Cause(Kind.NONDETERMINISTIC, COMPILE), 2, 4000, COMPILE));
  }

  @Test
  public void sameActionDigest_changedOutputIsNondeterministic() throws Exception {
    Consumer<ExecLogEntry.Spawn.Builder> setDigest =
        compile -> compile.setDigest(Digest.newBuilder().setHash("action").setSizeBytes(1));
    Result result =
        ExecLogDiffer.diff(
            compileAndLink("s", "o1", "b", setDigest), compileAndLink("s", "o2", "b", setDigest));

    assertThat(result.causes())
        .containsExactly(
            new CauseStats(new Cause(Kind.NONDETERMINISTIC, COMPILE), 2, 4000, COMPILE));
  }

  @Test
  public void differentActionDigestWithoutVisibleDifference_isUnknown() throws Exception {
    Result result =
        ExecLogDiffer.diff(
            compileAndLink(
                "s",
                "o",
                "b",
                compile -> compile.setDigest(Digest.newBuilder().setHash("action1"))),
            compileAndLink(
                "s",
                "o",
                "b",
                compile -> compile.setDigest(Digest.newBuilder().setHash("action2"))));

    assertThat(result.different()).isEqualTo(1);
    assertThat(result.causes()).hasSize(1);
    assertThat(result.causes().get(0).cause().kind()).isEqualTo(Kind.UNKNOWN);
  }

  @Test
  public void addedInput() throws Exception {
    Log before = new Log();
    before.spawn(
        spawn("Compile", before.inputSet(before.file("a.cc", "s")), before.file("out/a.o", "o")));
    Log after = new Log();
    after.spawn(
        spawn(
            "Compile",
            after.inputSet(after.file("a.cc", "s"), after.file("a.h", "h")),
            after.file("out/a.o", "o")));

    Result result = ExecLogDiffer.diff(before.build(), after.build());

    assertThat(result.causes())
        .containsExactly(new CauseStats(new Cause(Kind.INPUTS, "1 added (a.h)"), 1, 2000, COMPILE));
  }

  @Test
  public void differentNestingOfSameInputs_isIdentical() throws Exception {
    Log before = new Log();
    before.spawn(
        spawn(
            "Compile",
            before.inputSet(before.file("a.cc", "s"), before.file("a.h", "h")),
            before.file("out/a.o", "o")));
    Log after = new Log();
    int headers = after.inputSet(after.file("a.h", "h"));
    after.spawn(
        spawn(
            "Compile",
            after.inputSet(List.of(after.file("a.cc", "s")), List.of(headers)),
            after.file("out/a.o", "o")));

    Result result = ExecLogDiffer.diff(before.build(), after.build());

    assertThat(result.identical()).isEqualTo(1);
    assertThat(result.causes()).isEmpty();
  }

  @Test
  public void changedInputBelowNestedSet() throws Exception {
    Log before = new Log();
    int headersBefore = before.inputSet(before.file("a.h", "h1"));
    before.spawn(
        spawn(
            "Compile",
            before.inputSet(List.of(before.file("a.cc", "s")), List.of(headersBefore)),
            before.file("out/a.o", "o1")));
    Log after = new Log();
    int headersAfter = after.inputSet(after.file("a.h", "h2"));
    after.spawn(
        spawn(
            "Compile",
            after.inputSet(List.of(after.file("a.cc", "s")), List.of(headersAfter)),
            after.file("out/a.o", "o2")));

    Result result = ExecLogDiffer.diff(before.build(), after.build());

    assertThat(result.causes())
        .containsExactly(new CauseStats(new Cause(Kind.FILE, "a.h"), 1, 2000, COMPILE));
  }

  @Test
  public void unmatchedSpawns() throws Exception {
    Log before = new Log();
    before.spawn(
        spawn("Compile", before.inputSet(before.file("a.cc", "s")), before.file("out/a.o", "o")));
    before.spawn(spawn("Old", 0, before.file("out/old", "x")));
    Log after = new Log();
    after.spawn(
        spawn("Compile", after.inputSet(after.file("a.cc", "s")), after.file("out/a.o", "o")));
    after.spawn(spawn("New", 0, after.file("out/new", "x")));

    Result result = ExecLogDiffer.diff(before.build(), after.build());

    assertThat(result.identical()).isEqualTo(1);
    assertThat(result.onlyBefore()).isEqualTo(1);
    assertThat(result.onlyAfter()).isEqualTo(1);
    assertThat(result.causes()).isEmpty();
  }

  @Test
  public void changedSourceBehindSymlinkAction_isCause() throws Exception {
    Result result = ExecLogDiffer.diff(symlinkedSource("s1", "o1"), symlinkedSource("s2", "o2"));

    assertThat(result.causes())
        .containsExactly(new CauseStats(new Cause(Kind.FILE, "a.cc"), 1, 2000, COMPILE));
  }

  private static CompactExecLog symlinkedSource(String sourceHash, String objectHash)
      throws IOException {
    Log log = new Log();
    log.symlinkAction("a.cc", "out/link.cc");
    log.spawn(
        spawn(
            "Compile",
            log.inputSet(log.file("out/link.cc", sourceHash)),
            log.file("out/a.o", objectHash)));
    return log.build();
  }

  @Test
  public void changedFileInOutputDirectory_isAttributedToProducer() throws Exception {
    Result result =
        ExecLogDiffer.diff(treeArtifact("t1", "f1", "o1"), treeArtifact("t2", "f2", "o2"));

    assertThat(result.causes())
        .containsExactly(
            new CauseStats(
                new Cause(Kind.FILE, "tree.tpl"), 2, 4000, "Generate out/tree [//:a]"));
  }

  private static CompactExecLog treeArtifact(
      String templateHash, String generatedHash, String objectHash) throws IOException {
    Log log = new Log();
    log.spawn(
        spawn(
            "Generate",
            log.inputSet(log.file("tree.tpl", templateHash)),
            log.directory("out/tree", "a.cc", generatedHash)));
    log.spawn(
        spawn(
            "Compile",
            log.inputSet(log.file("out/tree/a.cc", generatedHash)),
            log.file("out/a.o", objectHash)));
    return log.build();
  }

  @Test
  public void repeatedSpawnsWithSameOutput_areMatchedInOrder() throws Exception {
    Result result = ExecLogDiffer.diff(twoAttempts("x", "y1"), twoAttempts("x", "y2"));

    assertThat(result.identical()).isEqualTo(1);
    assertThat(result.causes())
        .containsExactly(
            new CauseStats(
                new Cause(Kind.ARGS, "y1 -> y2"), 1, 2000, "Test out/test.log #2 [//:a]"));
  }

  private static CompactExecLog twoAttempts(String firstArg, String secondArg) throws IOException {
    Log log = new Log();
    log.spawn(spawn("Test", 0, log.file("out/test.log", "l")).addArgs(firstArg));
    log.spawn(spawn("Test", 0, log.file("out/test.log", "l")).addArgs(secondArg));
    return log.build();
  }

  @Test
  public void read_rejectsOtherFormats() throws Exception {
    Path path = Files.createTempFile("json", ".tmp");
    Files.writeString(path, "{\n}\n", UTF_8);

    IOException e = assertThrows(IOException.class, () -> CompactExecLog.read(path));

    assertThat(e).hasMessageThat().contains("not an execution log in the compact format");
  }

  @Test
  public void print() throws Exception {
    Result result =
        ExecLogDiffer.diff(compileAndLink("s1", "o1", "b1"), compileAndLink("s2", "o2", "b2"));
    StringWriter out = new StringWriter();

    ExecLogDiffer.print(result, new PrintWriter(out, true), /* maxCauses= */ 0);

    List<String> lines = java.util.Arrays.asList(out.toString().split("\\R"));
    assertThat(lines)
        .containsExactly(
            "Spawns: 2 before, 2 after",
            "Matched: 0 identical, 2 different",
            "Unmatched: 0 only before, 0 only after",
            "",
            "Causes, by the number of matched spawns that differ because of them:",
            "",
            "1. file: a.cc",
            "   2 spawns taking 4.000s, first: " + COMPILE)
        .inOrder();
  }

  private static EnvironmentVariable env(String name, String value) {
    return EnvironmentVariable.newBuilder().setName(name).setValue(value).build();
  }
}
