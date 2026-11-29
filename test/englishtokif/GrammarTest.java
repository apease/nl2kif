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
 * Tests of the command line of {@link Grammar}: one test per option.
 */
public class GrammarTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Grammar::main, "-h");
        assertTrue(help.out(), help.out().contains("Grammar class"));
        assertTrue(help.out(), help.out().contains(" s <grammar>"));
        assertTrue(help.out(), help.out().contains(" t <grammar> \"<phrase>\""));
        assertTrue(help.out(), help.out().contains(" w <grammar> <v|a|r> <word>"));
        assertTrue(help.out(), help.out().contains(" d <grammar>"));
        assertTrue(help.out(), help.out().contains(" p <Symbol>"));
        assertEquals(help.out(), Cli.run(Grammar::main).out());
    }

    //=======================================
    /** -s prints the size of the grammar. */
    @Test public void size() {
        Cli.Output output = Cli.run(Grammar::main, "-s", Cli.sumoGrammar());
        assertTrue(output.toString(), output.out().matches("(?s)\\d+ states, \\d+ templates, \\d+ term phrases, .*"));
    }

    //=======================================
    /** -t prints the SUMO symbols of a phrase, best first, with their priors. */
    @Test public void terms() {
        Cli.Output output = Cli.run(Grammar::main, "-t", Cli.sumoGrammar(), "car");
        assertTrue(output.toString(), output.out().startsWith("Automobile\t"));
    }

    //=======================================
    /** -w prints the WordNet senses of a verb. */
    @Test public void wordNetSenses() {
        Cli.Output output = Cli.run(Grammar::main, "-w", Cli.sumoGrammar(), "v", "walk");
        assertTrue(output.toString(), output.out().contains("Walking\t=\t"));
    }

    //=======================================
    /**
     * -d prints the graph of states and transitions (of the tiny grammar, whose graph is short).
     *
     * @throws Exception if the tiny grammar cannot be built
     */
    @Test public void describe() throws Exception {
        Cli.Output output = Cli.run(Grammar::main, "-d", Cli.tinyGrammar());
        assertTrue(output.toString(), output.out().startsWith("q0"));
        assertTrue(output.toString(), output.out().contains("--%1--> q1"));
    }

    //=======================================
    /** -p prints the English phrase made from a symbol's name. */
    @Test public void phraseOfSymbol() {
        assertEquals("positional attribute\n", Cli.run(Grammar::main, "-p", "PositionalAttribute").out());
    }
}
