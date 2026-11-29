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
 * Tests of the command line of {@link Parser}: one test per option.
 */
public class ParserTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Parser::main, "-h");
        assertTrue(help.out(), help.out().contains("Parser class"));
        assertTrue(help.out(), help.out().contains(" p <grammar> \"<sentence>\""));
        assertTrue(help.out(), help.out().contains(" t <grammar> <ProcessTypes.csv> \"<sentence>\""));
        assertTrue(help.out(), help.out().contains(" n <grammar> \"<sentence>\""));
        assertTrue(help.out(), help.out().contains(" u <grammar> \"<sentence>\""));
        assertTrue(help.out(), help.out().contains(" a <grammar> \"<sentence>\""));
        assertEquals(help.out(), Cli.run(Parser::main).out());
    }

    //=======================================
    /** -p prints the readings, best first, with their scores. */
    @Test public void readings() {
        Cli.Output output = Cli.run(Parser::main, "-p", Cli.sumoGrammar(), "My wheel is a part of my car.");
        assertTrue(output.toString(), output.out().startsWith("(part MyWheel MyCar)   [score "));
    }

    //=======================================
    /** -p says when a sentence has no reading. */
    @Test public void noReading() {
        Cli.Output output = Cli.run(Parser::main, "-p", Cli.sumoGrammar(), "Glorp the florb wug.");
        assertTrue(output.toString(), output.out().startsWith("(no reading)"));
    }

    //=======================================
    /** -t uses the case roles of a ProcessTypes sheet, and prints the interpretations it rejected. */
    @Test public void processTypes() {
        Cli.Output output = Cli.run(Parser::main, "-t", Cli.sumoGrammar(), "data/ProcessTypes.csv", "John walks to a store.");
        assertTrue(output.toString(), output.out().contains("(destination ?W ?S)"));
        assertTrue(output.toString(), output.out().contains("rejected: "));
    }

    //=======================================
    /** -n writes tense relative to Now. */
    @Test public void tenseNow() {
        Cli.Output output = Cli.run(Parser::main, "-n", Cli.sumoGrammar(), "John walked.");
        assertTrue(output.toString(), output.out().contains("(earlier (WhenFn ?W) Now)"));
        assertFalse(Cli.run(Parser::main, "-p", Cli.sumoGrammar(), "John walked.").out().contains("Now"));
    }

    //=======================================
    /** -u prints the words the lexicon does not know. */
    @Test public void unknownWords() {
        assertEquals("[glorp]\n", Cli.run(Parser::main, "-u", Cli.sumoGrammar(), "The glorp flies.").out());
    }

    //=======================================
    /** -a moves an adverb before a verb to the end of its clause (the tokens do not keep the final full stop). */
    @Test public void adverb() {
        assertEquals("John throws the ball quickly\n",
                     Cli.run(Parser::main, "-a", Cli.sumoGrammar(), "John quickly throws the ball.").out());
        assertEquals("(no adverb before a verb)\n", Cli.run(Parser::main, "-a", Cli.sumoGrammar(), "John throws the ball.").out());
    }
}
