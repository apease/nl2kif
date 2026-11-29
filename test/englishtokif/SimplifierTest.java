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
 * Tests of the command line of {@link Simplifier}: one test per option. The model is
 * stood in for by a command that always replies "John walks to a store."
 */
public class SimplifierTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Simplifier::main, "-h");
        assertTrue(help.out(), help.out().contains("Simplifier class"));
        assertTrue(help.out(), help.out().contains(" s <grammar> <llmSpec> \"<sentence>\""));
        assertTrue(help.out(), help.out().contains(" a <grammar> <llmSpec> \"<sentence>\""));
        assertTrue(help.out(), help.out().contains(" x \"<text>\""));
        assertTrue(help.out(), help.out().contains(" c \"<reply>\""));
        assertEquals(help.out(), Cli.run(Simplifier::main).out());
    }

    private static final String MODEL = "command:echo John walks to a store.";

    //=======================================
    /** -s does not ask the model about a sentence the parser reads well. */
    @Test public void simplifyIfNeeded() {
        Cli.Output output = Cli.run(Simplifier::main, "-s", Cli.sumoGrammar(), MODEL, "My wheel is a part of my car.");
        assertTrue(output.toString(), output.out().contains("chosen: My wheel is a part of my car."));
        assertFalse(output.toString(), output.out().contains("(simplified)"));
        assertTrue(output.toString(), output.out().contains("(part MyWheel MyCar)"));
    }

    //=======================================
    /** -a always asks the model, and uses its rewrite when the parser reads it. */
    @Test public void simplifyAlways() {
        Cli.Output output = Cli.run(Simplifier::main, "-a", Cli.sumoGrammar(), MODEL, "John, who is tall, strolls to the shop.");
        assertTrue(output.toString(), output.out().contains("chosen: John walks to a store. (simplified)"));
        assertTrue(output.toString(), output.out().contains("(instance ?W Walking)"));
    }

    //=======================================
    /** -x splits a text into sentences. */
    @Test public void sentences() {
        assertEquals("John walks.\nMary runs!\nDoes Bob swim?\n",
                     Cli.run(Simplifier::main, "-x", "John walks. Mary runs! Does Bob swim?").out());
    }

    //=======================================
    /** -c cleans a model's reply of labels and quotes. */
    @Test public void clean() {
        assertEquals("John walks.\n", Cli.run(Simplifier::main, "-c", "Output: \"John walks.\"").out());
    }
}
