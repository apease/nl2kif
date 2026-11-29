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
 * Tests of the command line of {@link Answerer}: one test per option, with the mock
 * sigma-rs of tools/mock_sigma.py.
 */
public class AnswererTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Answerer::main, "-h");
        assertTrue(help.out(), help.out().contains("Answerer class"));
        assertTrue(help.out(), help.out().contains(" a <grammar> <sigmaExe> <db> \"<question>\" \"<statement>\"..."));
        assertTrue(help.out(), help.out().contains(" s \"<expected>\" \"<answer>\""));
        assertEquals(help.out(), Cli.run(Answerer::main).out());
    }

    //=======================================
    /**
     * -a translates the statements and answers a yes-no question and a what-question from
     * them (with the tiny grammar).
     *
     * @throws Exception if the tiny grammar cannot be built
     */
    @Test public void answer() throws Exception {
        String db = temp.getRoot().toPath().resolve("db").toString();
        Cli.Output yes = Cli.run(Answerer::main, "-a", Cli.tinyGrammar(), Cli.mockSigma(), db,
                                 "Is my wheel a part of my car?", "My wheel is a part of my car.");
        assertTrue(yes.toString(), yes.out().contains("(part MyWheel MyCar)"));
        assertTrue(yes.toString(), yes.out().contains("yes (Proved)"));
        Cli.Output what = Cli.run(Answerer::main, "-a", Cli.tinyGrammar(), Cli.mockSigma(), db,
                                  "What is a part of my car?", "My wheel is a part of my car.");
        assertTrue(what.toString(), what.out().contains("MyWheel (Proved)"));
    }

    //=======================================
    /** -s compares two answers loosely. */
    @Test public void same() {
        assertEquals("the same\n", Cli.run(Answerer::main, "-s", "John", "john.").out());
        assertEquals("different\n", Cli.run(Answerer::main, "-s", "John", "Mary").out());
    }
}
