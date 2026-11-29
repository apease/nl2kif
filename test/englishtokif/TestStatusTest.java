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
 * Tests of the command line of {@link TestStatus}: one test per option, with the test
 * problems of test/data/tests.txt: one that passes, one with a wrong translation and a
 * question.
 */
public class TestStatusTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(TestStatus::main, "-h");
        assertTrue(help.out(), help.out().contains("TestStatus class"));
        assertTrue(help.out(), help.out().contains(" r <testfile>"));
        assertTrue(help.out(), help.out().contains(" t <grammar> \"<sentence>\" \"<expected formula>\""));
        assertTrue(help.out(), help.out().contains(" s <grammar> [testfile...] [status options]"));
        assertEquals(help.out(), Cli.run(TestStatus::main).out());
    }

    private static final String TESTS = "test/data/tests.txt";

    //=======================================
    /** -r reads a test file and prints its tests: line, category, sentence and expected translation. */
    @Test public void read() {
        Cli.Output output = Cli.run(TestStatus::main, "-r", TESTS);
        assertTrue(output.toString(), output.out().contains("Small\tmy wheel is a part of my car\t=> (part MyWheel MyCar)"));
        assertTrue(output.toString(), output.out().contains("Small\tIs my wheel a part of my car?"));
    }

    //=======================================
    /** -t runs one test: a pass, and a wrong translation explained. */
    @Test public void one() {
        Cli.Output pass = Cli.run(TestStatus::main, "-t", Cli.sumoGrammar(), "my wheel is a part of my car", "(part MyWheel MyCar)");
        assertTrue(pass.toString(), pass.out().startsWith("Pass"));
        Cli.Output wrong = Cli.run(TestStatus::main, "-t", Cli.sumoGrammar(), "my car is a part of my wheel", "(part MyWheel MyCar)");
        assertTrue(wrong.toString(), wrong.out().startsWith("Wrong translation"));
    }

    //=======================================
    /**
     * -s runs the status command: writes the page and the baseline, and answers the question
     * with the mock provers (in a new process, as the command ends the process on errors).
     *
     * @throws Exception if the command cannot be run or its files read
     */
    @Test public void status() throws Exception {
        Path dir = temp.getRoot().toPath();
        Path page = dir.resolve("status.html"), baseline = dir.resolve("baseline.txt");
        Cli.Output output = Cli.fork("", "TestStatus", "-s", Cli.tinyGrammar(), TESTS, "-o", page.toString(),
                                     "--process-types", "none", "--baseline", baseline.toString(),
                                     "--sigma", Cli.mockSigma(), "--sigma-db", dir.resolve("db").toString(),
                                     "--vampire", Cli.mockVampire(), "--timeout", "60");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("Pass                         2"));
        assertTrue(output.toString(), output.out().contains("Wrong translation            1"));
        assertTrue(Files.readString(page).contains("<html"));
        assertTrue(Files.readString(baseline).contains("=> (part MyCar MyWheel)"));
    }

    //=======================================
    /**
     * -s with --selftest adds the template round trips (two, for the tiny grammar's one
     * template, which pass): 3 passes, the wrong translation, and the question unchecked
     * (there is no prover).
     *
     * @throws Exception if the command cannot be run
     */
    @Test public void statusSelftest() throws Exception {
        Path page = temp.getRoot().toPath().resolve("status.html");
        Cli.Output output = Cli.fork("", "TestStatus", "-s", Cli.tinyGrammar(), TESTS, "--selftest", "-o", page.toString(),
                                     "--process-types", "none");
        assertEquals(output.toString(), 0, output.exit());
        assertTrue(output.toString(), output.out().contains("Pass                         3"));
        assertTrue(output.toString(), output.out().contains("Unchecked                    1"));
    }
}
