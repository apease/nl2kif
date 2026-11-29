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
 * Tests of the command line of {@link Tokenizer}: one test per option.
 */
public class TokenizerTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Tokenizer::main, "-h");
        assertTrue(help.out(), help.out().contains("Tokenizer class"));
        assertTrue(help.out(), help.out().contains(" h - "));
        assertTrue(help.out(), help.out().contains(" t \"<text>\""));
        assertTrue(help.out(), help.out().contains(" n \"<text>\""));
        assertTrue(help.out(), help.out().contains(" k \"<text>\""));
        assertEquals(help.out(), Cli.run(Tokenizer::main).out());
    }

    //=======================================
    /** -t prints the tokens, one per line, without the full stop. */
    @Test public void tokens() {
        Cli.Output output = Cli.run(Tokenizer::main, "-t", "John's dog doesn't bark.");
        assertEquals(output.toString(), "John's\ndog\ndoesn't\nbark\n", output.out());
    }

    //=======================================
    /** -n prints each token with its lower-case normalized form, separated by a tab. */
    @Test public void normalized() {
        Cli.Output output = Cli.run(Tokenizer::main, "-n", "The Dog barks.");
        assertTrue(output.toString(), output.out().contains("The\tthe\n"));
        assertTrue(output.toString(), output.out().contains("Dog\tdog\n"));
    }

    //=======================================
    /** -k prints the lookup key: lower case, with single spaces. */
    @Test public void key() {
        assertEquals("the big dog\n", Cli.run(Tokenizer::main, "-k", "The Big  Dog").out());
    }
}
