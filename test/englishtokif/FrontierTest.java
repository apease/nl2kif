package englishtokif;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Tests of the command line of {@link Frontier}: one test per option, with the mock of
 * the provider's API in tools/mock_frontier_server.py and NL2KIF homes made for each test.
 */
public class FrontierTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    //=======================================
    /** -h, and no arguments, print the help screen with every option. */
    @Test public void help() {
        Cli.Output help = Cli.run(Frontier::main, "-h");
        assertTrue(help.out(), help.out().contains("Frontier class"));
        assertTrue(help.out(), help.out().contains(" a [model]"));
        assertTrue(help.out(), help.out().contains(" r - "));
        assertTrue(help.out(), help.out().contains(" s - "));
        assertTrue(help.out(), help.out().contains(" c [model]"));
        assertTrue(help.out(), help.out().contains(" n <fraction used> <reset time>"));
        assertTrue(help.out(), help.out().contains(" p [model] \"<message>\""));
        assertEquals(help.out(), Cli.run(Frontier::main).out());
    }

    //=======================================
    /**
     * -a asks whether Frontier model LLM may be used, explaining what is sent where; "y" and a key
     * authorize it, and the key is kept readable only by the user.
     *
     * @throws Exception if the folder cannot be made
     */
    @Test public void authorize() throws Exception {
        Path home = temp.newFolder("home").toPath();
        Cli.Output output = Cli.runAt(home, null, "y\nsk-ant-test-key\ny\n", Frontier::main, "-a");
        assertTrue(output.toString(), output.out().contains("Use Frontier model LLM to simplify sentences? [Y/n]"));
        assertTrue(output.toString(), output.out().contains("sent over the"));
        assertTrue(output.toString(), output.out().contains("Frontier model LLM is authorized"));
        assertTrue(Files.readString(home.resolve("frontier.properties")).contains("authorized=yes"));
        if (System.getenv("ANTHROPIC_API_KEY") == null)
            assertEquals("sk-ant-test-key", Files.readString(home.resolve("anthropic-api-key")).strip());
    }

    //=======================================
    /**
     * -a with the answer "n" records that Frontier model LLM may not be used.
     *
     * @throws Exception if the folder cannot be made
     */
    @Test public void decline() throws Exception {
        Path home = temp.newFolder("home").toPath();
        Cli.Output output = Cli.runAt(home, null, "n\n", Frontier::main, "-a");
        assertTrue(output.toString(), output.out().contains("Frontier model LLM will not be used"));
        assertTrue(Files.readString(home.resolve("frontier.properties")).contains("authorized=no"));
    }

    //=======================================
    /**
     * -r takes the authorization back.
     *
     * @throws Exception if the folder cannot be made
     */
    @Test public void revoke() throws Exception {
        Path home = Cli.authorizedHome(temp.newFolder("home").toPath());
        Cli.Output output = Cli.runAt(home, null, "", Frontier::main, "-r");
        assertTrue(output.toString(), output.out().contains("no longer authorized"));
        assertTrue(Cli.runAt(home, null, "", Frontier::main, "-s").out().startsWith("Frontier model LLM is not authorized"));
    }

    //=======================================
    /**
     * -s says whether Frontier model LLM is authorized and where the key comes from, without showing it.
     *
     * @throws Exception if the folder cannot be made
     */
    @Test public void status() throws Exception {
        Path empty = temp.newFolder("empty").toPath();
        assertTrue(Cli.runAt(empty, null, "", Frontier::main, "-s").out().startsWith("Frontier model LLM has not been asked about"));
        Path home = Cli.authorizedHome(temp.newFolder("home").toPath());
        Cli.Output output = Cli.runAt(home, null, "", Frontier::main, "-s");
        assertTrue(output.toString(), output.out().startsWith("Frontier model LLM is authorized"));
        assertFalse(output.toString(), output.out().contains("sk-ant-test-key"));
    }

    //=======================================
    /**
     * -c queries the budget: frontier below 95% (with the notice due), local at 95% or
     * more, and local without an authorization. It ends the process, so it runs in a new one.
     *
     * @throws Exception if the mock server or the process cannot be run
     */
    @Test public void check() throws Exception {
        Path home = Cli.authorizedHome(temp.newFolder("home").toPath());
        try (Cli.MockFrontier mock = Cli.mockFrontier("0.55,0.97", false)) {
            Map<String, String> props = Map.of("nl2kif.home", home.toString(), "nl2kif.anthropic.url", mock.url());
            Cli.Output first = Cli.fork(props, "", "Frontier", "-c");
            assertEquals(first.toString(), 0, first.exit());
            assertTrue(first.toString(), first.out().contains("55% used, 45% left; it resets at "));
            assertTrue(first.toString(), first.out().contains("notice: 50% of Frontier model LLM's token budget"));
            assertTrue(first.toString(), first.out().endsWith("frontier\n"));
            Cli.Output second = Cli.fork(props, "", "Frontier", "-c");
            assertEquals(second.toString(), 3, second.exit());
            assertTrue(second.toString(), second.out().contains("so the local model is used instead"));
            assertTrue(second.toString(), second.out().endsWith("local\n"));
        }
        Cli.Output unauthorized = Cli.fork("", "Frontier", "-c");
        assertEquals(unauthorized.toString(), 4, unauthorized.exit());
        assertTrue(unauthorized.toString(), unauthorized.out().endsWith("local\n"));
    }

    //=======================================
    /**
     * -c explains an account with no API credits, and a key that is not valid, with their own
     * exit status (6), and says the local model is used.
     *
     * @throws Exception if the mock server or the process cannot be run
     */
    @Test public void checkAccountProblems() throws Exception {
        Path home = Cli.authorizedHome(temp.newFolder("home").toPath());
        try (Cli.MockFrontier mock = Cli.mockFrontier("0.1", false, "credit")) {
            Cli.Output output = Cli.fork(Map.of("nl2kif.home", home.toString(), "nl2kif.anthropic.url", mock.url()), "", "Frontier", "-c");
            assertEquals(output.toString(), 6, output.exit());
            assertTrue(output.toString(), output.out().contains("its account has no API credits"));
            assertTrue(output.toString(), output.out().contains("Plans & Billing"));
            assertTrue(output.toString(), output.out().endsWith("local\n"));
        }
        try (Cli.MockFrontier mock = Cli.mockFrontier("0.1", false, "key")) {
            Cli.Output output = Cli.fork(Map.of("nl2kif.home", home.toString(), "nl2kif.anthropic.url", mock.url()), "", "Frontier", "-c");
            assertEquals(output.toString(), 6, output.exit());
            assertTrue(output.toString(), output.out().contains("the API key is not valid"));
        }
    }

    //=======================================
    /** -n prints the notice for a budget: none below 50%, one at 50%, 75% and 90%, the switch at 95%. */
    @Test public void notices() {
        String reset = "2026-11-29T23:00:00Z";
        assertEquals("no notice\n", Cli.run(Frontier::main, "-n", "0.3", reset).out());
        assertTrue(Cli.run(Frontier::main, "-n", "0.5", reset).out().startsWith("notice: 50% of Frontier model LLM's token budget"));
        assertTrue(Cli.run(Frontier::main, "-n", "0.8", reset).out().startsWith("notice: 75% of"));
        assertTrue(Cli.run(Frontier::main, "-n", "0.91", reset).out().startsWith("notice: 90% of"));
        Cli.Output switched = Cli.run(Frontier::main, "-n", "0.95", reset);
        assertTrue(switched.toString(), switched.out().contains("so the local model is used instead"));
        assertTrue(switched.toString(), switched.out().contains("It resets at "));
    }

    //=======================================
    /**
     * -p sends a message to Frontier model LLM (the mock) and prints the reply and the budget, read from
     * the token limit headers or from a subscription's unified headers.
     *
     * @throws Exception if the mock server cannot be run
     */
    @Test public void prompt() throws Exception {
        Path home = Cli.authorizedHome(temp.newFolder("home").toPath());
        try (Cli.MockFrontier mock = Cli.mockFrontier("0.2", false)) {
            Cli.Output output = Cli.runAt(home, mock.url(), "", Frontier::main, "-p", "Simplify this.");
            assertTrue(output.toString(), output.out().startsWith("John walks to a store.\n"));
            assertTrue(output.toString(), output.out().contains("(tokens limit): 20% used, 80% left"));
        }
        try (Cli.MockFrontier mock = Cli.mockFrontier("0.6", true)) {
            Cli.Output output = Cli.runAt(home, mock.url(), "", Frontier::main, "-p", "Simplify this.");
            assertTrue(output.toString(), output.out().contains("(5-hour window): 60% used, 40% left"));
        }
    }
}
