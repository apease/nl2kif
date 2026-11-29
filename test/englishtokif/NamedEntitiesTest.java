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
 * Tests of the command line of {@link NamedEntities}: one test per option.
 */
public class NamedEntitiesTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(NamedEntities::main, "-h");
        assertTrue(help.out(), help.out().contains("NamedEntities class"));
        assertTrue(help.out(), help.out().contains(" w <word>"));
        assertTrue(help.out(), help.out().contains(" i \"<name>\""));
        assertTrue(help.out(), help.out().contains(" c <word>"));
        assertEquals(help.out(), Cli.run(NamedEntities::main).out());
    }

    //=======================================
    /** -w says which of the name word lists a word is in. */
    @Test public void wordLists() {
        assertEquals("inc: company suffix\n", Cli.run(NamedEntities::main, "-w", "inc").out());
        assertEquals("zzz: in none of the lists\n", Cli.run(NamedEntities::main, "-w", "zzz").out());
    }

    //=======================================
    /** -i prints the initials used for a name's variable. */
    @Test public void initials() {
        assertEquals("RC\n", Cli.run(NamedEntities::main, "-i", "Roaring Creek").out());
    }

    //=======================================
    /** -c says whether a word is capitalized like part of a name. */
    @Test public void capitalized() {
        assertEquals("McDonald is capitalized like a name\n", Cli.run(NamedEntities::main, "-c", "McDonald").out());
        assertEquals("mcdonald is not capitalized like a name\n", Cli.run(NamedEntities::main, "-c", "mcdonald").out());
    }
}
