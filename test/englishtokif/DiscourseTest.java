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
 * Tests of the command line of {@link Discourse}: one test per option.
 */
public class DiscourseTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Discourse::main, "-h");
        assertTrue(help.out(), help.out().contains("Discourse class"));
        assertTrue(help.out(), help.out().contains(" r <grammar> \"<sentence>\"... \"<last sentence>\""));
        assertTrue(help.out(), help.out().contains(" p \"<sentence>\""));
        assertEquals(help.out(), Cli.run(Discourse::main).out());
    }

    //=======================================
    /** -r resolves the pronouns of the last sentence to the referents of the earlier ones. */
    @Test public void resolve() {
        Cli.Output output = Cli.run(Discourse::main, "-r", Cli.sumoGrammar(), "John owns a car.", "He drives it.");
        assertTrue(output.toString(), output.out().contains("read as: John drives the car."));
        assertTrue(output.toString(), output.out().contains("He = x1 = John"));
    }

    //=======================================
    /** -p prints the positions of the pronouns. */
    @Test public void pronouns() {
        assertEquals("0\n2\n", Cli.run(Discourse::main, "-p", "He drives it.").out());
    }
}
