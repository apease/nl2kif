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
 * Tests of the command line of {@link Template}: one test per option.
 */
public class TemplateTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Template::main, "-h");
        assertTrue(help.out(), help.out().contains("Template class"));
        assertTrue(help.out(), help.out().contains(" e <relation> \"<format>\""));
        assertEquals(help.out(), Cli.run(Template::main).out());
    }

    //=======================================
    /** -e prints the arity and the positive and negated word sequences of a template. */
    @Test public void elements() {
        Cli.Output output = Cli.run(Template::main, "-e", "part", "%1 is %n a &%part of %2");
        assertTrue(output.toString(), output.out().contains("arity 2"));
        assertTrue(output.toString(), output.out().contains("positive: [%1, is, a, part, of, %2]"));
        assertTrue(output.toString(), output.out().contains("negated:  [%1, is, not, a, part, of, %2]"));
    }
}
