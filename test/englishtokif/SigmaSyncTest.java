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
 * Tests of the command line of {@link SigmaSync}: one test per option, with the tiny
 * grammar and the mock sigma-rs of tools/mock_sigma.py.
 */
public class SigmaSyncTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(SigmaSync::main, "-h");
        assertTrue(help.out(), help.out().contains("SigmaSync class"));
        assertTrue(help.out(), help.out().contains(" c <grammar>"));
        assertTrue(help.out(), help.out().contains(" s <grammar> <sigmaExe> <db>"));
        assertTrue(help.out(), help.out().contains(" m <db>"));
        assertEquals(help.out(), Cli.run(SigmaSync::main).out());
    }

    //=======================================
    /**
     * -c says whether the grammar is current with its SUMO files.
     *
     * @throws Exception if the tiny grammar cannot be built
     */
    @Test public void check() throws Exception {
        assertTrue(Cli.run(SigmaSync::main, "-c", Cli.tinyGrammar()).out().startsWith("current:"));
    }

    //=======================================
    /**
     * -s loads the grammar's files into the database once; -m then lists them.
     *
     * @throws Exception if the tiny grammar cannot be built
     */
    @Test public void syncAndManifest() throws Exception {
        String db = temp.getRoot().toPath().resolve("db").toString();
        Cli.Output first = Cli.run(SigmaSync::main, "-s", Cli.tinyGrammar(), Cli.mockSigma(), db);
        assertTrue(first.toString(), first.err().contains("sigma-rs now has the grammar's 1 SUMO files"));
        Cli.Output second = Cli.run(SigmaSync::main, "-s", Cli.tinyGrammar(), Cli.mockSigma(), db);
        assertTrue(second.toString(), second.out().contains("have the same 1 .kif files"));
        assertFalse(second.toString(), second.err().contains("now has"));
        Cli.Output manifest = Cli.run(SigmaSync::main, "-m", db);
        assertTrue(manifest.toString(), manifest.out().startsWith("sumo\tMerge.kif\t"));
    }

    //=======================================
    /** -m reports a database that was never loaded. */
    @Test public void noManifest() {
        String db = temp.getRoot().toPath().resolve("never").toString();
        assertTrue(Cli.run(SigmaSync::main, "-m", db).out().startsWith("no stamp file"));
    }
}
