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
 * Tests of the command line of {@link Questions}: one test per option.
 */
public class QuestionsTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Questions::main, "-h");
        assertTrue(help.out(), help.out().contains("Questions class"));
        assertTrue(help.out(), help.out().contains(" l \"<text>\""));
        assertTrue(help.out(), help.out().contains(" r \"<question>\""));
        assertTrue(help.out(), help.out().contains(" q <grammar> \"<question>\""));
        assertEquals(help.out(), Cli.run(Questions::main).out());
    }

    //=======================================
    /** -l says whether a text looks like a question. */
    @Test public void looksLikeQuestion() {
        assertEquals("a question\n", Cli.run(Questions::main, "-l", "Where did John go?").out());
        assertEquals("not a question\n", Cli.run(Questions::main, "-l", "John went home.").out());
    }

    //=======================================
    /** -r prints the kind of question and its statement forms. */
    @Test public void rewrite() {
        Cli.Output output = Cli.run(Questions::main, "-r", "Where did John go?");
        assertTrue(output.toString(), output.out().startsWith("WH ?WHERE"));
        assertTrue(output.toString(), output.out().contains("John go to ?WHERE"));
    }

    //=======================================
    /** -q prints the readings of a question as conjectures, with the asked-for variable quantified. */
    @Test public void conjectures() {
        Cli.Output output = Cli.run(Questions::main, "-q", Cli.sumoGrammar(), "What is a part of my car?");
        assertTrue(output.toString(), output.out().contains("(exists (?WHAT) (part ?WHAT MyCar))"));
    }
}
