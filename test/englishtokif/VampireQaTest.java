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
 * Tests of the command line of {@link VampireQa}: one test per option.
 */
public class VampireQaTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(VampireQa::main, "-h");
        assertTrue(help.out(), help.out().contains("VampireQa class"));
        assertTrue(help.out(), help.out().contains(" k \"<TPTP term>\""));
        assertTrue(help.out(), help.out().contains(" o \"<conjecture>\""));
        assertTrue(help.out(), help.out().contains(" p <vampireOutput.txt> \"<conjecture>\""));
        assertTrue(help.out(), help.out().contains(" v <vampire>"));
        assertEquals(help.out(), Cli.run(VampireQa::main).out());
    }

    //=======================================
    /** -k prints a TPTP term as SUO-KIF. */
    @Test public void kifOfTptp() {
        assertEquals("June\n", Cli.run(VampireQa::main, "-k", "s__June").out());
    }

    //=======================================
    /** -o prints the outermost existential variables of a conjecture. */
    @Test public void outerVariables() {
        assertEquals("[?X, ?Y]\n", Cli.run(VampireQa::main, "-o", "(exists (?X ?Y) (part ?X ?Y))").out());
    }

    //=======================================
    /** -p reads Vampire's output (test/data/vampire-answer.txt) and prints the answer and the values found. */
    @Test public void parseOutput() {
        Cli.Output output = Cli.run(VampireQa::main, "-p", "test/data/vampire-answer.txt", "(exists (?X) (part ?X MyCar))");
        assertTrue(output.toString(), output.out().startsWith("PROVED"));
        assertTrue(output.toString(), output.out().contains("?X=MyWheel"));
    }

    //=======================================
    /** -v prints Vampire's version (of the mock Vampire here). */
    @Test public void version() {
        assertTrue(Cli.run(VampireQa::main, "-v", Cli.mockVampire()).out().contains("0.0.0-mock"));
    }
}
