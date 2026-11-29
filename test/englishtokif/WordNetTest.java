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
 * Tests of the command line of {@link WordNet}: one test per option, with the tiny
 * WordNet files of test/data/WordNetMappings.
 */
public class WordNetTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(WordNet::main, "-h");
        assertTrue(help.out(), help.out().contains("WordNet class"));
        assertTrue(help.out(), help.out().contains(" l <WordNetMappingsDir>"));
        assertTrue(help.out(), help.out().contains(" c <word>"));
        assertEquals(help.out(), Cli.run(WordNet::main).out());
    }

    //=======================================
    /** -l loads the mappings into an empty grammar and prints the counts. */
    @Test public void load() {
        Cli.Output output = Cli.run(WordNet::main, "-l", "test/data/WordNetMappings");
        assertTrue(output.toString(), output.out().contains("nounPhrases=1"));
        assertTrue(output.toString(), output.out().contains("verbs=1"));
        assertTrue(output.toString(), output.out().contains("firstNames=2"));
    }

    //=======================================
    /** -c makes a SUMO symbol from a WordNet word. */
    @Test public void camel() {
        assertEquals("AlbertEinstein\n", Cli.run(WordNet::main, "-c", "Albert_Einstein").out());
    }
}
