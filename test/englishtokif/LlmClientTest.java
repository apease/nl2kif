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
 * Tests of the command line of {@link LlmClient}: one test per option. A model is
 * stood in for by a command that prints a fixed reply.
 */
public class LlmClientTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(LlmClient::main, "-h");
        assertTrue(help.out(), help.out().contains("LlmClient interface"));
        assertTrue(help.out(), help.out().contains(" d <spec>"));
        assertTrue(help.out(), help.out().contains(" c <spec> \"<message>\""));
        assertTrue(help.out(), help.out().contains(" s \"<text>\""));
        assertEquals(help.out(), Cli.run(LlmClient::main).out());
    }

    //=======================================
    /** -d describes the client a specification gives. */
    @Test public void describe() {
        assertEquals("Ollama qwen at http://localhost:11434\n", Cli.run(LlmClient::main, "-d", "ollama:qwen").out());
        assertTrue(Cli.run(LlmClient::main, "-d", "command:echo hi").out().startsWith("command echo hi"));
        assertTrue(Cli.run(LlmClient::main, "-d", "frontier:test-model").out().startsWith("Frontier model LLM test-model (API"));
    }

    //=======================================
    /** -c sends a message and prints the reply. */
    @Test public void chat() {
        Cli.Output output = Cli.run(LlmClient::main, "-c", "command:echo hello there", "Say hello");
        assertEquals(output.toString(), "hello there\n", output.out());
    }

    //=======================================
    /**
     * -c with a frontier: specification sends the message to Frontier model LLM (the mock of the provider's API).
     *
     * @throws Exception if the mock server cannot be run
     */
    @Test public void chatFrontier() throws Exception {
        Path home = Cli.authorizedHome(temp.newFolder("home").toPath());
        try (Cli.MockFrontier mock = Cli.mockFrontier("0.1", false)) {
            Cli.Output output = Cli.runAt(home, mock.url(), "", LlmClient::main, "-c", "frontier:test-model", "Simplify this.");
            assertEquals(output.toString(), "John walks to a store.\n", output.out());
        }
    }

    //=======================================
    /** -s removes a thinking section. */
    @Test public void stripThinking() {
        assertEquals("The answer\n", Cli.run(LlmClient::main, "-s", "<think>hmm</think>The answer").out());
    }
}
