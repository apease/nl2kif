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
 * Tests of the command line of {@link StatusPage}: one test per option.
 */
public class StatusPageTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(StatusPage::main, "-h");
        assertTrue(help.out(), help.out().contains("StatusPage class"));
        assertTrue(help.out(), help.out().contains(" d <out.html>"));
        assertTrue(help.out(), help.out().contains(" m <milliseconds>"));
        assertEquals(help.out(), Cli.run(StatusPage::main).out());
    }

    //=======================================
    /**
     * -d writes a demonstration page.
     *
     * @throws Exception if the page cannot be read
     */
    @Test public void demonstration() throws Exception {
        Path page = temp.getRoot().toPath().resolve("demo.html");
        Cli.Output output = Cli.run(StatusPage::main, "-d", page.toString());
        assertTrue(output.toString(), output.out().contains("written to " + page));
        String html = Files.readString(page);
        assertTrue(html.startsWith("<!DOCTYPE html>") || html.contains("<html"));
    }

    //=======================================
    /** -m prints a time as the page shows it. */
    @Test public void milliseconds() {
        assertEquals("65 s\n", Cli.run(StatusPage::main, "-m", "65432").out());
    }
}
