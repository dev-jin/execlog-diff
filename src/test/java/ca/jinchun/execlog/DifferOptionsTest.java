package ca.jinchun.execlog;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class DifferOptionsTest {

  @Test
  public void positionalLogs() {
    DifferOptions options = DifferOptions.parse(new String[] {"before.log", "after.log"});

    assertThat(options.logPaths()).containsExactly("before.log", "after.log").inOrder();
    assertThat(options.outputPath()).isNull();
    assertThat(options.maxCauses()).isEqualTo(DifferOptions.DEFAULT_MAX_CAUSES);
    assertThat(options.help()).isFalse();
  }

  @Test
  public void namedLogs() {
    DifferOptions options =
        DifferOptions.parse(new String[] {"--log_path=before.log", "--log_path", "after.log"});

    assertThat(options.logPaths()).containsExactly("before.log", "after.log").inOrder();
  }

  @Test
  public void outputPathAndMaxCauses() {
    DifferOptions options =
        DifferOptions.parse(
            new String[] {"--output_path=report.txt", "--max_causes", "0", "a.log", "b.log"});

    assertThat(options.outputPath()).isEqualTo("report.txt");
    assertThat(options.maxCauses()).isEqualTo(0);
  }

  @Test
  public void doubleDashEndsOptions() {
    DifferOptions options = DifferOptions.parse(new String[] {"--", "--odd.log", "after.log"});

    assertThat(options.logPaths()).containsExactly("--odd.log", "after.log").inOrder();
  }

  @Test
  public void help() {
    DifferOptions options = DifferOptions.parse(new String[] {"a.log", "--help"});

    assertThat(options.help()).isTrue();
  }

  @Test
  public void rejectsWrongNumberOfLogs() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> DifferOptions.parse(new String[] {"a.log"}));
    assertThat(e).hasMessageThat().contains("Exactly two logs");

    e =
        assertThrows(
            IllegalArgumentException.class,
            () -> DifferOptions.parse(new String[] {"a.log", "b.log", "c.log"}));
    assertThat(e).hasMessageThat().contains("got 3");
  }

  @Test
  public void rejectsUnknownOption() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> DifferOptions.parse(new String[] {"--verbose", "a.log", "b.log"}));
    assertThat(e).hasMessageThat().contains("Unknown option --verbose");
  }

  @Test
  public void rejectsBadMaxCauses() {
    assertThrows(
        IllegalArgumentException.class,
        () -> DifferOptions.parse(new String[] {"--max_causes=many", "a.log", "b.log"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> DifferOptions.parse(new String[] {"--max_causes=-1", "a.log", "b.log"}));
  }

  @Test
  public void rejectsMissingValue() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> DifferOptions.parse(new String[] {"a.log", "b.log", "--output_path"}));
    assertThat(e).hasMessageThat().contains("requires a value");
  }
}
