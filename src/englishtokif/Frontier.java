package englishtokif;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * The Frontier model LLM, through the provider's Messages API, used in place of the local
 * model to simplify sentences the grammar cannot read. It is the default when the user has
 * authorized it; the local model (Ollama and the other kinds of {@link LlmClient}) is the
 * fallback.
 *
 * <h3>Authorization</h3>
 * Frontier model LLM is used only after the user has said yes to it: {@link #askAuthorization} explains
 * what is sent where and who pays, asks "Use Frontier model LLM?", and asks for an API key if there is
 * none (the environment variable ANTHROPIC_API_KEY, or the file anthropic-api-key, readable
 * only by the user). The answer is kept in frontier.properties. Both files are in the folder
 * {@link #home} (~/.nl2kif). start.sh asks the first time it runs; the -a option of this
 * class asks again, and -r takes the authorization back.
 *
 * <h3>The token budget</h3>
 * Every reply of the API carries rate limit headers: how many tokens are left in the current
 * period and when the period resets (anthropic-ratelimit-tokens-*, and the input and output
 * token limits; for a subscription, the unified utilization headers). {@link Budget#of} reads
 * them, and {@link #query} asks for them with a minimal request. A notice is printed when 50%,
 * 75% and 90% of the budget is used, with the time it resets; at 95% the local model is used
 * instead, until the budget resets ({@link Budgeted}). start.sh and wiki2kif.sh query the
 * budget when they start (option -c).
 *
 * <p>Major methods: {@link #client} (the client for a translate or chat run: FrontierLlm with the
 * local model as fallback, or the local model alone), {@link #query}, {@link #notice},
 * {@link #authorized} and {@link #askAuthorization}. Uses {@link LlmClient} and {@link Json};
 * used by {@link Main}, {@link Chat} and {@link LlmClient#of} (the frontier: kind).</p>
 */
public final class Frontier {

    /** The Frontier model LLM's model, used unless another is given. */
    static final String DEFAULT_MODEL = "claude-sonnet-5-5";
    /** the provider's API. */
    static final String DEFAULT_URL = "https://api.anthropic.com";
    /** The share of the budget used at which a notice is printed. */
    static final int[] NOTICE_LEVELS = {50, 75, 90};
    /** The share of the budget used at which the local model is used instead. */
    static final int SWITCH_LEVEL = 95;
    /** Where API keys are made. */
    static final String KEYS_PAGE = "https://platform.claude.com/settings/keys";

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z");

    //=======================================
    /**
     * No instances: the class has only static methods and nested classes.
     */
    private Frontier() {}

    //=======================================
    /**
     * The folder of NL2KIF's own files: the system property nl2kif.home, else the
     * environment variable NL2KIF_HOME, else ~/.nl2kif.
     *
     * @return the folder
     */
    static Path home() {
        String dir = System.getProperty("nl2kif.home");
        if (dir == null || dir.isBlank()) dir = System.getenv("NL2KIF_HOME");
        return dir == null || dir.isBlank() ? Path.of(System.getProperty("user.home"), ".nl2kif") : Path.of(dir);
    }

    //=======================================
    /**
     * The file that keeps the user's authorization.
     *
     * @return home()/frontier.properties
     */
    static Path consentFile() { return home().resolve("frontier.properties"); }

    //=======================================
    /**
     * The file that may keep the API key.
     *
     * @return home()/anthropic-api-key
     */
    static Path keyFile() { return home().resolve("anthropic-api-key"); }

    //=======================================
    /**
     * The address of the provider's API: the system property nl2kif.anthropic.url, else the
     * environment variable ANTHROPIC_BASE_URL, else {@link #DEFAULT_URL}.
     *
     * @param given an address given on the command line, or null
     * @return the address
     */
    static String url(String given) {
        if (given != null && !given.isBlank()) return given;
        String url = System.getProperty("nl2kif.anthropic.url");
        if (url == null || url.isBlank()) url = System.getenv("ANTHROPIC_BASE_URL");
        return url == null || url.isBlank() ? DEFAULT_URL : url;
    }

    //=======================================
    /**
     * The API key: the environment variable ANTHROPIC_API_KEY, else the contents of
     * {@link #keyFile}.
     *
     * @return the key, or null if there is none
     */
    static String apiKey() {
        String key = System.getenv("ANTHROPIC_API_KEY");
        if (key != null && !key.isBlank()) return key.strip();
        try {
            if (Files.isRegularFile(keyFile())) {
                String text = Files.readString(keyFile()).strip();
                if (!text.isEmpty()) return text;
            }
        } catch (IOException error) {
            // no readable key file
        }
        return null;
    }

    //=======================================
    /**
     * Where the API key comes from, for messages (the key itself is never shown).
     *
     * @return "ANTHROPIC_API_KEY", the key file's path, or "none"
     */
    static String keySource() {
        String key = System.getenv("ANTHROPIC_API_KEY");
        if (key != null && !key.isBlank()) return "the environment variable ANTHROPIC_API_KEY";
        return apiKey() != null ? keyFile().toString() : "none";
    }

    //=======================================
    /**
     * Read the user's recorded answer.
     *
     * @return the properties of frontier.properties (empty if there is no file)
     */
    static Properties consent() {
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(consentFile())) {
            props.load(reader);
        } catch (IOException error) {
            // no answer recorded
        }
        return props;
    }

    //=======================================
    /**
     * Decide whether the user has authorized the use of Frontier model LLM.
     *
     * @return true if frontier.properties says provider=frontier and authorized=yes
     */
    static boolean authorized() {
        Properties props = consent();
        return ("frontier".equals(props.getProperty("provider")) || "claude".equals(props.getProperty("provider"))) && "yes".equals(props.getProperty("authorized"));
    }

    //=======================================
    /**
     * Record the user's answer. Side effect: writes frontier.properties.
     *
     * @param yes whether Frontier model LLM may be used
     * @param model the model the user was asked about
     * @throws IOException if the file cannot be written
     */
    static void record(boolean yes, String model) throws IOException {
        Files.createDirectories(home());
        Properties props = new Properties();
        props.setProperty("provider", "frontier");
        props.setProperty("model", model);
        props.setProperty("authorized", yes ? "yes" : "no");
        props.setProperty("answered", Instant.now().toString());
        try (var writer = Files.newBufferedWriter(consentFile())) {
            props.store(writer, "NL2KIF: may sentences be sent to Frontier model LLM to be simplified?"
                                + " Change the answer with: java -cp build englishtokif.Frontier -a (ask again) or -r (revoke)");
        }
    }

    //=======================================
    /**
     * Ask the user whether Frontier model LLM may be used, explaining what is sent where and who pays,
     * and, if the answer is yes and there is no API key, ask for one and offer to keep it.
     * Side effects: prints the questions, reads the answers, writes frontier.properties and
     * possibly the key file.
     *
     * @param in where the answers are read from
     * @param out where the questions are printed
     * @param model the Frontier model LLM's model name that would be used
     * @return true if Frontier model LLM may be used and there is a key
     * @throws IOException if the answers cannot be read or the files written
     */
    static boolean askAuthorization(BufferedReader in, PrintStream out, String model) throws IOException {
        out.println("NL2KIF can use a Frontier model LLM (" + model + "), instead of the local");
        out.println("model to rewrite sentences its grammar cannot read. If you agree:");
        out.println("  - those sentences, with the instructions in data/simplify-prompt.txt, are sent over the");
        out.println("    internet to the provider's API (" + url(null) + "), under your API account;");
        out.println("  - the requests are billed to that account at the provider's API prices;");
        out.println("  - you are told when 50%, 75% and 90% of the account's token budget for the current period");
        out.println("    is used, and when it resets; at 95% NL2KIF uses the local model until it resets.");
        out.println("Your answer is kept in " + consentFile() + ". To change it later:");
        out.println("  java -cp build englishtokif.Frontier -a   (ask again)    -r   (take it back)");
        out.print("Use Frontier model LLM to simplify sentences? [Y/n] ");
        out.flush();
        String answer = in.readLine();
        boolean yes = answer != null && (answer.isBlank() || answer.strip().toLowerCase().startsWith("y"));
        record(yes, model);
        if (!yes) {
            out.println("Frontier model LLM will not be used; the local model simplifies sentences.");
            return false;
        }
        if (apiKey() == null && !askKey(in, out)) {
            out.println("No API key, so the local model is used for now. Set ANTHROPIC_API_KEY, or run");
            out.println("  java -cp build englishtokif.Frontier -a   again with a key.");
            return false;
        }
        out.println("Frontier model LLM is authorized (key from " + keySource() + ").");
        return true;
    }

    //=======================================
    /**
     * Ask for an API key, without showing it as it is typed when there is a terminal, and
     * offer to keep it in the key file, readable only by the user. Side effects: prints the
     * questions and may write the key file.
     *
     * @param in where the answers are read from (when there is no terminal)
     * @param out where the questions are printed
     * @return true if a key was given
     * @throws IOException if the answers cannot be read or the file written
     */
    private static boolean askKey(BufferedReader in, PrintStream out) throws IOException {
        out.println("No Anthropic API key was found (ANTHROPIC_API_KEY, or " + keyFile() + ").");
        out.println("Make one at " + KEYS_PAGE + " and paste it here, or press Enter to skip.");
        Console console = Transcript.stdinIsTerminal() ? System.console() : null;
        String key;
        if (console != null) {
            char[] typed = console.readPassword("API key: ");
            key = typed == null ? null : new String(typed);
        } else {
            out.print("API key: ");
            out.flush();
            key = in.readLine();
        }
        if (key == null || key.isBlank()) return false;
        key = key.strip();
        out.print("Keep the key in " + keyFile() + " (readable only by you)? [Y/n] ");
        out.flush();
        String keep = console != null ? console.readLine() : in.readLine();
        if (keep == null || keep.isBlank() || keep.strip().toLowerCase().startsWith("y")) {
            saveKey(key);
            out.println("Kept in " + keyFile() + ".");
        } else {
            out.println("Not kept: set ANTHROPIC_API_KEY before starting NL2KIF.");
            return false;
        }
        return true;
    }

    //=======================================
    /**
     * Write the key file, readable and writable only by the user where the file system
     * allows it. Side effect: writes the file.
     *
     * @param key the key
     * @throws IOException if the file cannot be written
     */
    static void saveKey(String key) throws IOException {
        Files.createDirectories(home());
        Path file = keyFile();
        Files.deleteIfExists(file);
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException notPosix) {
            Files.createFile(file);
        }
        Files.writeString(file, key + "\n");
    }

    /**
     * How much of the token budget is used: the share used, when the budget resets, and which
     * limit it is (the most used one).
     */
    public record Budget(double used, Instant reset, String window) {

        //=======================================
        /**
         * The share used as a whole percentage.
         *
         * @return 0 to 100
         */
        int percentUsed() { return (int) Math.floor(Math.max(0, Math.min(1, used)) * 100 + 1e-9); }

        //=======================================
        /**
         * The highest notice level reached: 0, 50, 75, 90, or 95 (switch to the local model).
         *
         * @return the level
         */
        int level() {
            int percent = percentUsed();
            if (percent >= SWITCH_LEVEL) return SWITCH_LEVEL;
            int level = 0;
            for (int notice : NOTICE_LEVELS) if (percent >= notice) level = notice;
            return level;
        }

        //=======================================
        /**
         * Describe the budget: "Frontier model LLM's token budget (tokens per minute): 52% used, 48% left;
         * it resets at 2026-11-29 14:23:00 PST".
         *
         * @return the description
         */
        String describe() {
            int percent = percentUsed();
            return "Frontier model LLM's token budget (" + window + "): " + percent + "% used, " + (100 - percent) + "% left; "
                   + (reset == null ? "the reset time is not known" : "it resets at " + localTime(reset));
        }

        //=======================================
        /**
         * Read the budget from the rate limit headers of a reply. The unified headers of a
         * subscription are read first (the representative window's utilization and reset);
         * otherwise the most used of the token, input token and output token limits.
         *
         * @param headers the reply's headers
         * @return the budget, or null if the reply has no rate limit headers
         */
        static Budget of(HttpHeaders headers) {
            Budget unified = unified(headers);
            if (unified != null) return unified;
            Budget most = null;
            for (String kind : new String[]{"tokens", "input-tokens", "output-tokens"}) {
                Double limit = number(headers, "anthropic-ratelimit-" + kind + "-limit");
                Double remaining = number(headers, "anthropic-ratelimit-" + kind + "-remaining");
                if (limit == null || remaining == null || limit <= 0) continue;
                Instant reset = instant(headers.firstValue("anthropic-ratelimit-" + kind + "-reset").orElse(null));
                Budget budget = new Budget(1 - remaining / limit, reset, kind.replace('-', ' ') + " limit");
                if (most == null || budget.used > most.used) most = budget;
            }
            return most;
        }

        //=======================================
        /**
         * Read the unified headers of a subscription: the window named by the
         * representative-claim header (five_hour or seven_day), or the more used one.
         *
         * @param headers the reply's headers
         * @return the budget, or null if there are no unified headers
         */
        private static Budget unified(HttpHeaders headers) {
            String claim = headers.firstValue("anthropic-ratelimit-unified-representative-claim").orElse("");
            Budget chosen = null;
            for (String[] window : new String[][]{{"5h", "five_hour", "5-hour window"}, {"7d", "seven_day", "7-day window"}}) {
                Double used = number(headers, "anthropic-ratelimit-unified-" + window[0] + "-utilization");
                if (used == null) continue;
                Instant reset = instant(headers.firstValue("anthropic-ratelimit-unified-" + window[0] + "-reset").orElse(null));
                Budget budget = new Budget(used, reset, window[2]);
                if (claim.equals(window[1])) return budget;
                if (chosen == null || budget.used > chosen.used) chosen = budget;
            }
            return chosen;
        }

        //=======================================
        /**
         * Read a header as a number.
         *
         * @param headers the headers
         * @param name the header
         * @return the number, or null if it is missing or not a number
         */
        private static Double number(HttpHeaders headers, String name) {
            try {
                return headers.firstValue(name).map(Double::valueOf).orElse(null);
            } catch (NumberFormatException error) {
                return null;
            }
        }

        //=======================================
        /**
         * Read a reset time: an RFC 3339 time, or seconds since 1970.
         *
         * @param text the header's value, or null
         * @return the time, or null if it cannot be read
         */
        static Instant instant(String text) {
            if (text == null || text.isBlank()) return null;
            try {
                return text.matches("\\d+(\\.\\d+)?") ? Instant.ofEpochSecond((long) Double.parseDouble(text)) : Instant.parse(text);
            } catch (RuntimeException error) {
                return null;
            }
        }
    }

    //=======================================
    /**
     * Write a time in this computer's time zone.
     *
     * @param time the time
     * @return the time, as "2026-11-29 14:23:00 PST"
     */
    static String localTime(Instant time) { return TIME.format(time.atZone(ZoneId.systemDefault())); }

    //=======================================
    /**
     * The notice for a budget, if one is due: at 50%, 75% and 90% used, and the switch to the
     * local model at 95%, each with the reset time.
     *
     * @param budget the budget
     * @return the notice, or null below 50%
     */
    static String notice(Budget budget) { return notice(budget, true); }

    //=======================================
    /**
     * The notice for a budget, if one is due (see {@link #notice(Budget)}).
     *
     * @param budget the budget
     * @param hasLocal whether there is a local model to switch to at 95%
     * @return the notice, or null below 50%
     */
    static String notice(Budget budget, boolean hasLocal) {
        int level = budget.level();
        if (level == 0) return null;
        String when = budget.reset() == null ? "" : " It resets at " + localTime(budget.reset()) + ".";
        if (level >= SWITCH_LEVEL)
            return "notice: " + budget.percentUsed() + "% of Frontier model LLM's token budget (" + budget.window() + ") is used, so "
                   + (hasLocal ? "the local model is used instead." : "Frontier model LLM is not used, and there is no local model to use.")
                   + (when.isEmpty() ? "" : when + " Frontier model LLM is used again after that.");
        return "notice: " + level + "% of Frontier model LLM's token budget (" + budget.window() + ") is used (" + budget.percentUsed()
               + "% now)." + when;
    }

    /**
     * A client for Frontier model LLM, through the provider's Messages API. It keeps the budget read from the
     * last reply's rate limit headers.
     */
    static final class FrontierLlm implements LlmClient {
        private final String model, url, key;
        private final Duration timeout;
        private final HttpClient http;
        private volatile Budget lastBudget;

        //=======================================
        /**
         * Make a Frontier model LLM client.
         *
         * @param model the model (empty: {@link #DEFAULT_MODEL})
         * @param url the API's address, or null for {@link Frontier#url}
         * @param timeout the time limit of each request
         * @param key the API key, or null for {@link Frontier#apiKey}
         */
        FrontierLlm(String model, String url, Duration timeout, String key) {
            this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model;
            String address = Frontier.url(url);
            this.url = address.endsWith("/") ? address.substring(0, address.length() - 1) : address;
            this.timeout = timeout;
            this.key = key != null ? key : apiKey();
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).proxy(ProxySelector.getDefault()).build();
        }

        //=======================================
        /**
         * The budget read from the last reply.
         *
         * @return the budget, or null if no reply had rate limit headers
         */
        Budget lastBudget() { return lastBudget; }

        //=======================================
        /**
         * Send a conversation to Frontier model LLM: the system messages as its system prompt, the rest
         * as its messages. Side effects: a request over the internet to the provider's API, billed
         * to the key's account; the reply's budget is kept.
         *
         * @param conversation the conversation
         * @return the text of the reply
         * @throws IOException if there is no key, the API cannot be reached or answers with an
         *         error, or the wait is interrupted
         */
        @Override public String chat(List<Message> conversation) throws IOException {
            return send(conversation, 1024);
        }

        //=======================================
        /**
         * Send a conversation with a limit on the reply's length.
         *
         * @param conversation the conversation
         * @param maxTokens the most tokens the reply may have
         * @return the text of the reply
         * @throws IOException if there is no key, the API cannot be reached or answers with an
         *         error, or the wait is interrupted
         */
        String send(List<Message> conversation, int maxTokens) throws IOException {
            if (key == null) throw new IOException("no Anthropic API key (set ANTHROPIC_API_KEY, or run Frontier -a)");
            HttpRequest request = HttpRequest.newBuilder(URI.create(url + "/v1/messages")).timeout(timeout)
                .header("content-type", "application/json")
                .header("x-api-key", key)
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(body(conversation, maxTokens), StandardCharsets.UTF_8)).build();
            HttpResponse<String> response;
            try {
                response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", error);
            } catch (IOException error) {
                throw new IOException("cannot reach the provider's API at " + url + ": " + error.getMessage(), error);
            }
            Budget budget = Budget.of(response.headers());
            if (budget != null) lastBudget = budget;
            if (response.statusCode() / 100 != 2) throw new ApiError(response.statusCode(), response.body());
            return text(Json.parse(response.body()));
        }

        //=======================================
        /**
         * Write the request: the model, the length limit, the system prompt and the messages.
         *
         * @param conversation the conversation
         * @param maxTokens the most tokens the reply may have
         * @return the JSON text
         */
        private String body(List<Message> conversation, int maxTokens) {
            StringBuilder system = new StringBuilder(), messages = new StringBuilder();
            for (Message message : conversation) {
                if (message.role().equals("system")) {
                    if (system.length() > 0) system.append("\n\n");
                    system.append(message.content());
                    continue;
                }
                if (messages.length() > 0) messages.append(',');
                messages.append("{\"role\":").append(Json.quote(message.role().equals("assistant") ? "assistant" : "user"))
                        .append(",\"content\":").append(Json.quote(message.content())).append('}');
            }
            return "{\"model\":" + Json.quote(model) + ",\"max_tokens\":" + maxTokens
                   + (system.length() > 0 ? ",\"system\":" + Json.quote(system.toString()) : "")
                   + ",\"messages\":[" + messages + "]}";
        }

        //=======================================
        /**
         * The text of a reply: its text blocks, joined.
         *
         * @param reply the reply, as read by {@link Json#parse}
         * @return the text, without any thinking section
         * @throws IOException if the reply has no text
         */
        private static String text(Object reply) throws IOException {
            if (!(Json.get(reply, "content") instanceof List<?> blocks)) throw new IOException("unexpected reply from the provider's API");
            StringBuilder out = new StringBuilder();
            for (Object block : blocks)
                if ("text".equals(Json.get(block, "type")) && Json.get(block, "text") instanceof String text) out.append(text);
            return LlmClient.stripThinking(out.toString());
        }

        //=======================================
        /**
         * Describe the client, for messages.
         *
         * @return "Frontier model LLM MODEL (API at URL)"
         */
        @Override public String describe() { return "Frontier model LLM " + model + " (API at " + url + ")"; }
    }

    /**
     * An error answer of the provider's API, with its status, its error type and message, and an
     * explanation of what to do: add credits, check the key, or wait.
     */
    static final class ApiError extends IOException {
        final int status;
        final String type;

        //=======================================
        /**
         * Read an error answer.
         *
         * @param status the HTTP status
         * @param body the answer's text: {"type":"error","error":{"type":...,"message":...}}
         */
        ApiError(int status, String body) {
            super(explain(status, field(body, "type"), field(body, "message")));
            this.status = status;
            this.type = field(body, "type");
        }

        //=======================================
        /**
         * Read a field of the error object of an answer.
         *
         * @param body the answer's text
         * @param name the field: type or message
         * @return its value, or "" if the answer is not such JSON
         */
        private static String field(String body, String name) {
            try {
                return Json.get(Json.parse(body), "error", name) instanceof String text ? text : "";
            } catch (RuntimeException notJson) {
                return name.equals("message") ? body.substring(0, Math.min(300, body.length())) : "";
            }
        }

        //=======================================
        /**
         * Explain an error answer, with what to do about it.
         *
         * @param status the HTTP status
         * @param type the error type, such as invalid_request_error
         * @param message the API's message
         * @return the explanation
         */
        static String explain(int status, String type, String message) {
            String what = "the provider's API answered " + status + (type.isEmpty() ? "" : " (" + type + ")") + ": " + message;
            if (message.toLowerCase().contains("credit balance"))
                return what + " -- the key works, but its account has no API credits: add credits in the provider's console"
                       + " under Plans & Billing. A chat subscription does not pay for API use.";
            if (status == 401)
                return what + " -- the API key is not valid: make a new one at " + KEYS_PAGE + " and run Frontier -a";
            if (status == 403)
                return what + " -- the key may not use this model or API: check its workspace in the provider's console";
            if (status == 404 && type.equals("not_found_error"))
                return what + " -- check the model name (--frontier-model)";
            if (status == 429 || status == 529)
                return what + " -- the API is busy or the rate limit is reached; the local model is used meanwhile";
            return what;
        }

        //=======================================
        /**
         * Decide whether the error is one of the account or the key, which waiting does not fix.
         *
         * @return true for missing credits, a bad key, or a key without permission
         */
        boolean accountProblem() {
            return status == 401 || status == 403 || getMessage().contains("has no API credits");
        }
    }

    //=======================================
    /**
     * Ask the API for the budget with a minimal request (a few tokens). Side effect: a
     * request over the internet, billed to the key's account.
     *
     * @param llm the client
     * @return the budget
     * @throws IOException if the request fails or the reply has no rate limit headers
     */
    static Budget query(FrontierLlm llm) throws IOException {
        try {
            llm.send(List.of(new LlmClient.Message("user", "Reply with the word OK.")), 8);
        } catch (IOException error) {
            // a rate limited reply (429) still says how much is used and when it resets; any other error is reported
            if (!(error instanceof ApiError apiError && apiError.status == 429) || llm.lastBudget() == null) throw error;
        }
        if (llm.lastBudget() == null) throw new IOException("the API's reply has no rate limit headers");
        return llm.lastBudget();
    }

    /**
     * A client that uses Frontier model LLM, and the local model when Frontier model LLM's budget is 95% used (until
     * it resets) or a request to Frontier model LLM fails. It prints the notices at 50%, 75% and 90%.
     */
    static final class Budgeted implements LlmClient {
        private final FrontierLlm llm;
        private final LlmClient local;
        private final PrintStream notices;
        private int noticed;
        private Instant localUntil;

        //=======================================
        /**
         * Make the client.
         *
         * @param llm the frontier model
         * @param local the local model, or null if there is none
         * @param notices where the notices are printed
         */
        Budgeted(FrontierLlm llm, LlmClient local, PrintStream notices) {
            this.llm = llm;
            this.local = local;
            this.notices = notices;
        }

        //=======================================
        /**
         * Note the budget of a reply: print the notice of each level newly reached, and switch
         * to the local model at 95%. Side effects: prints notices; may switch.
         *
         * @param budget the budget, or null
         */
        void note(Budget budget) {
            if (budget == null) return;
            int level = budget.level();
            if (level < noticed) noticed = 0;               // the budget has been reset
            if (level > noticed) {
                notices.println(notice(budget, local != null));
                noticed = level;
            }
            if (level >= SWITCH_LEVEL)
                localUntil = budget.reset() != null ? budget.reset() : Instant.now().plus(Duration.ofHours(1));
        }

        //=======================================
        /**
         * Decide whether Frontier model LLM is used for the next request: not while the budget is 95%
         * used and has not reset. Side effect: prints a notice when Frontier model LLM is used again.
         *
         * @return true for Frontier model LLM
         */
        boolean usingFrontier() {
            if (localUntil == null) return true;
            if (Instant.now().isBefore(localUntil)) return false;
            localUntil = null;
            noticed = 0;
            notices.println("notice: the Frontier model LLM's token budget has reset; Frontier model LLM is used again.");
            return true;
        }

        //=======================================
        /**
         * Send a conversation to Frontier model LLM, or to the local model (see the class description).
         * Side effects: requests to the models; notices printed.
         *
         * @param conversation the conversation
         * @return the reply
         * @throws IOException if the model used fails and there is no other to use
         */
        @Override public String chat(List<Message> conversation) throws IOException {
            if (usingFrontier()) {
                try {
                    String reply = llm.chat(conversation);
                    note(llm.lastBudget());
                    return reply;
                } catch (IOException error) {
                    note(llm.lastBudget());
                    if (local == null) throw error;
                    notices.println("notice: FrontierLlm failed (" + error.getMessage() + "); using " + local.describe());
                }
            }
            if (local == null) throw new IOException("Frontier model LLM's token budget is " + SWITCH_LEVEL + "% used, and there is no local model");
            return local.chat(conversation);
        }

        //=======================================
        /**
         * Describe the client, for messages.
         *
         * @return the frontier model, and the fallback
         */
        @Override public String describe() {
            return llm.describe() + ", with " + (local == null ? "no local model" : local.describe()) + " as the fallback";
        }
    }

    /** The command line settings of the frontier model: whether to use it, the model and the API's address. */
    static final class Settings {
        boolean use = true;
        String model = DEFAULT_MODEL;
        String url;

        //=======================================
        /**
         * Read one frontier option of a command line: --frontier, --no-frontier,
         * --frontier-model MODEL or --frontier-url URL. Side effect: changes these settings.
         *
         * @param args the command line
         * @param index the position of the option
         * @return how many words the option took (0 if it is not a frontier option)
         */
        int parse(String[] args, int index) {
            switch (args[index]) {
                case "--frontier" -> { use = true; return 1; }
                case "--no-frontier" -> { use = false; return 1; }
                case "--frontier-model" -> { model = args[index + 1]; use = true; return 2; }
                case "--frontier-url" -> { url = args[index + 1]; return 2; }
                default -> { return 0; }
            }
        }
    }

    //=======================================
    /**
     * The model client for a translate or chat run: FrontierLlm with the local model as the
     * fallback, when the frontier model is wanted, authorized and has a key; otherwise the
     * local model alone. Side effect: prints why Frontier model LLM is not used, when it was wanted.
     *
     * @param settings the frontier settings
     * @param local the local model, or null if there is none
     * @param messages where notes and notices are printed
     * @return the client, or null if there is no model at all
     */
    static LlmClient client(Settings settings, LlmClient local, PrintStream messages) {
        if (!settings.use) return local;
        String why = !authorized() ? "it is not authorized (run: java -cp build englishtokif.Frontier -a)"
                   : apiKey() == null ? "there is no API key (set ANTHROPIC_API_KEY, or run Frontier -a)" : null;
        if (why != null) {
            messages.println("note: FrontierLlm is not used because " + why + "; "
                             + (local == null ? "no sentences are simplified" : "using " + local.describe()));
            return local;
        }
        return new Budgeted(new FrontierLlm(settings.model, settings.url, Duration.ofSeconds(120), null), local, messages);
    }

    //=======================================
    /**
     * Print the command line interface.
     */
    public static void showHelp() {

        System.out.println("Frontier class: use Frontier model LLM, instead of the local model, with the user's authorization");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  a [model] - ask the user whether Frontier model LLM may be used (and for an API key if there is none),");
        System.out.println("      and record the answer");
        System.out.println("  r - take the authorization back");
        System.out.println("  s - say whether Frontier model LLM is authorized, and where the API key comes from");
        System.out.println("  c [model] - query Frontier model LLM's token budget, print it with any notice (50%, 75%, 90%) and the");
        System.out.println("      reset time, and print on the last line the model to use: frontier or local (exit");
        System.out.println("      status 0: frontier; 3: 95% used; 4: not authorized or no key; 5: the query failed;");
        System.out.println("      6: the account or key cannot be used, such as an account with no API credits)");
        System.out.println("  n <fraction used> <reset time> - print the notice for a budget (reset: RFC 3339 or seconds)");
        System.out.println("  p [model] \"<message>\" - send one message to Frontier model LLM, print the reply and the budget");
        System.out.println("  The API's address: ANTHROPIC_BASE_URL (default " + DEFAULT_URL + "); the model's default: "
                           + DEFAULT_MODEL);
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and by start.sh and wiki2kif.sh:
     * see {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws IOException if an answer cannot be read or a file written
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 1 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        BufferedReader stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String model = args.length > 1 && !args[0].equals("-n") && !args[0].equals("-p") ? args[1] : DEFAULT_MODEL;
        switch (args[0]) {
            case "-a" -> askAuthorization(stdin, System.out, model);
            case "-r" -> {
                record(false, model);
                System.out.println("Frontier model LLM is no longer authorized (recorded in " + consentFile() + ").");
            }
            case "-s" -> System.out.println(status());
            case "-c" -> System.exit(check(model));
            case "-n" -> {
                if (args.length < 3) { showHelp(); return; }
                String notice = notice(new Budget(Double.parseDouble(args[1]), Budget.instant(args[2]), "tokens limit"));
                System.out.println(notice == null ? "no notice" : notice);
            }
            case "-p" -> {
                if (args.length < 2) { showHelp(); return; }
                FrontierLlm llm = new FrontierLlm(args.length > 2 ? args[1] : DEFAULT_MODEL, null, Duration.ofSeconds(120), null);
                System.out.println(llm.chat(List.of(new LlmClient.Message("user", args[args.length - 1]))));
                if (llm.lastBudget() != null) System.out.println(llm.lastBudget().describe());
            }
            default -> showHelp();
        }
    }

    //=======================================
    /**
     * Describe the authorization: the answer recorded, the model asked about, and where the
     * key comes from.
     *
     * @return the description
     */
    static String status() {
        Properties props = consent();
        List<String> lines = new ArrayList<>();
        lines.add(authorized() ? "Frontier model LLM is authorized (" + props.getProperty("model", DEFAULT_MODEL) + ", answered "
                                 + props.getProperty("answered", "?") + ")"
                               : props.isEmpty() ? "Frontier model LLM has not been asked about (run with -a)"
                               : "Frontier model LLM is not authorized (answered " + props.getProperty("answered", "?") + ")");
        lines.add("API key: " + keySource());
        lines.add("answers kept in " + consentFile());
        return String.join("\n", lines);
    }

    //=======================================
    /**
     * Check whether Frontier model LLM can be used now, for the scripts: print the budget, any notice,
     * and on the last line "frontier" or "local". Side effects: prints; a minimal request to
     * the API.
     *
     * @param model the model
     * @return the exit status: 0 frontier; 3 the budget is 95% used; 4 not authorized or no
     *         key; 5 the query failed; 6 the account or key cannot be used (no API credits, a
     *         key that is not valid or has no permission)
     */
    static int check(String model) {
        if (!authorized()) {
            System.out.println("Frontier model LLM is not authorized (run: java -cp build englishtokif.Frontier -a); using the local model");
            System.out.println("local");
            return 4;
        }
        if (apiKey() == null) {
            System.out.println("there is no Anthropic API key (set ANTHROPIC_API_KEY, or run Frontier -a); using the local model");
            System.out.println("local");
            return 4;
        }
        FrontierLlm llm = new FrontierLlm(model, null, Duration.ofSeconds(60), null);
        Budget budget;
        try {
            budget = query(llm);
        } catch (IOException error) {
            System.out.println("could not query Frontier model LLM's token budget: " + error.getMessage());
            System.out.println("the local model is used; once that is fixed, Frontier model LLM is used the next time NL2KIF starts");
            System.out.println("local");
            return error instanceof ApiError apiError && apiError.accountProblem() ? 6 : 5;
        }
        System.out.println(budget.describe());
        String notice = notice(budget);
        if (notice != null) System.out.println(notice);
        boolean ok = budget.level() < SWITCH_LEVEL;
        System.out.println(ok ? "frontier" : "local");
        return ok ? 0 : 3;
    }
}
