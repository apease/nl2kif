package englishtokif;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Tests of the command line of {@link Progress}: one test per option. The
 * verbosity is kept in a static field, so the tests that set it run in a new process.
 */
public class ProgressTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Progress::main, "-h");
        assertTrue(help.out(), help.out().contains("Progress class"));
        assertTrue(help.out(), help.out().contains(" s <seconds>"));
        assertTrue(help.out(), help.out().contains(" t <seconds>"));
        assertTrue(help.out(), help.out().contains(" l <level> \"<message>\""));
        assertEquals(help.out(), Cli.run(Progress::main).out());
    }

    //=======================================
    /** -s runs an operation under the spinner and prints "done" after it. */
    @Test public void spinner() {
        Cli.Output output = Cli.run(Progress::main, "-s", "0.2");
        assertTrue(output.toString(), output.out().contains("done"));
    }

    //=======================================
    /** -t prints a duration as the messages show it. */
    @Test public void time() {
        assertEquals("1 min 15 s\n", Cli.run(Progress::main, "-t", "75").out());
    }

    //=======================================
    /**
     * -l prints a message (on standard error, where all progress messages go) only if the
     * verbosity is at least its level.
     *
     * @throws Exception if the process cannot be run
     */
    @Test public void level() throws Exception {
        assertTrue(Cli.fork("", "Progress", "-l", "0", "always").err().contains("always"));
        assertFalse(Cli.fork("", "Progress", "-l", "2", "hidden").err().contains("hidden"));
        assertTrue(Cli.fork("", "Progress", "-vv", "-l", "2", "shown").err().contains("shown"));
    }
}
