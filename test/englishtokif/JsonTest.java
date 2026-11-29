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
 * Tests of the command line of {@link Json}: one test per option.
 */
public class JsonTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Json::main, "-h");
        assertTrue(help.out(), help.out().contains("Json class"));
        assertTrue(help.out(), help.out().contains(" q \"<text>\""));
        assertTrue(help.out(), help.out().contains(" p '<json>'"));
        assertTrue(help.out(), help.out().contains(" g '<json>'"));
        assertEquals(help.out(), Cli.run(Json::main).out());
    }

    //=======================================
    /** -q quotes a text as a JSON string literal. */
    @Test public void quote() {
        assertEquals("\"say \\\"hi\\\"\"\n", Cli.run(Json::main, "-q", "say \"hi\"").out());
    }

    //=======================================
    /** -p reads JSON text and prints the value read. */
    @Test public void parse() {
        assertEquals("{a=[1.0, 2.0, {b=c}]}\n", Cli.run(Json::main, "-p", "{\"a\":[1,2,{\"b\":\"c\"}]}").out());
    }

    //=======================================
    /** -g follows a path of keys and indexes. */
    @Test public void get() {
        assertEquals("c\n", Cli.run(Json::main, "-g", "{\"a\":[1,2,{\"b\":\"c\"}]}", "a", "2", "b").out());
    }
}
