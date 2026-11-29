package englishtokif;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * A chat with a large language model running on this machine. There are three ways to
 * reach one:
 * <ul>
 *   <li>{@code ollama:MODEL}: an Ollama server (by default at http://localhost:11434), its
 *       /api/chat;</li>
 *   <li>{@code openai:MODEL}: any server with the OpenAI chat-completions interface, such as
 *       llama.cpp's llama-server, LM Studio, vLLM or LocalAI (by default at
 *       http://localhost:8080), its /v1/chat/completions;</li>
 *   <li>{@code command:CMD}: a program run once per request, given the whole conversation as
 *       plain text on standard input, whose standard output is the reply (for example
 *       {@code command:llama-cli -m model.gguf -no-cnv --temp 0 -f /dev/stdin});</li>
 *   <li>{@code frontier:MODEL}: the Frontier model LLM, through the provider's Messages API,
 *       with the user's authorization (see {@link Frontier}).</li>
 * </ul>
 * Requests use temperature 0, so that the same sentence is simplified the same way.
 *
 * Major methods: {@link #of} makes a client from a specification, and {@link #chat} sends a
 * conversation. Used by {@link Simplifier}, which asks the model to rewrite sentences that
 * the grammar cannot read; uses {@link Json} for the servers' messages.
 */
public interface LlmClient {
    /**
     * One turn of a conversation: its role (system, user or assistant) and its text.
     */
    record Message(String role, String content) {}

    //=======================================
    /**
     * Send a conversation to the model.
     *
     * @param conversation the conversation, in order
     * @return the model's reply
     * @throws IOException if the model cannot be reached or gives no reply
     */
    String chat(List<Message> conversation) throws IOException;

    //=======================================
    /**
     * Describe the client, for messages.
     *
     * @return a short description
     */
    String describe();

    //=======================================
    /**
     * Make a client from a specification such as {@code ollama:llama3.1:8b},
     * {@code openai:qwen2.5-7b-instruct}, {@code command:...} or {@code frontier:MODEL}
     * (the Frontier model LLM, through the provider's API: see {@link Frontier}).
     *
     * @param spec the specification
     * @param url the server's address, overriding the default (null: the default)
     * @param timeout the time limit of each request
     * @return the client
     * @throws IllegalArgumentException for an unknown kind, or a command: with no command
     */
    static LlmClient of(String spec, String url, Duration timeout) {
        int colon = spec.indexOf(':');
        String kind = colon < 0 ? spec : spec.substring(0, colon);
        String rest = colon < 0 ? "" : spec.substring(colon + 1);
        return switch (kind.toLowerCase()) {
            case "ollama" -> new Ollama(rest.isEmpty() ? "llama3.1:8b" : rest,
                                        url != null ? url : "http://localhost:11434", timeout);
            case "openai" -> new OpenAi(rest.isEmpty() ? "local-model" : rest,
                                        url != null ? url : "http://localhost:8080", timeout);
            case "command" -> {
                if (rest.isBlank()) throw new IllegalArgumentException("command: needs a command line");
                yield new Command(rest, timeout);
            }
            case "frontier", "claude" -> new Frontier.FrontierLlm(rest, url, timeout, null);
            default -> throw new IllegalArgumentException(
                "unknown LLM kind \"" + kind + "\": use ollama:MODEL, openai:MODEL, command:CMD or frontier:MODEL");
        };
    }

    //=======================================
    /**
     * Remove a reasoning model's &lt;think&gt;...&lt;/think&gt; section from a reply.
     *
     * @param text the reply (may be null)
     * @return the reply without the section, without surrounding whitespace ("" for null)
     */
    static String stripThinking(String text) {
        return text == null ? "" : text.replaceAll("(?s)<think>.*?</think>", "").trim();
    }

    /**
     * What the two web-server clients share: the model, the server's address, the time limit
     * and the connection. Connects only to local servers, so no proxy is used.
     */
    abstract class Http implements LlmClient {
        final String model, url;
        final Duration timeout;
        final HttpClient http;

        //=======================================
        /**
         * Make a web-server client.
         *
         * @param model the model's name
         * @param url the server's address (a final slash is dropped)
         * @param timeout the time limit of each request
         */
        Http(String model, String url, Duration timeout) {
            this.model = model;
            this.url = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            this.timeout = timeout;
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                                  .proxy(HttpClient.Builder.NO_PROXY).build();
        }

        //=======================================
        /**
         * Send a JSON request to the server and read the JSON reply. Side effect: a network
         * request to the local server.
         *
         * @param path the path on the server
         * @param body the JSON request
         * @param headers extra request headers
         * @return the reply, as read by {@link Json#parse}
         * @throws IOException if the server cannot be reached, does not answer with success, or
         *         the wait is interrupted
         */
        Object post(String path, String body, Map<String, String> headers) throws IOException {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url + path)).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            headers.forEach(builder::header);
            HttpResponse<String> response;
            try {
                response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (java.net.ConnectException error) {
                throw new IOException("no LLM server at " + url + " (is it running?)", error);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", error);
            }
            if (response.statusCode() / 100 != 2)
                throw new IOException("LLM server " + url + path + " answered " + response.statusCode() + ": "
                                      + response.body().substring(0, Math.min(300, response.body().length())));
            return Json.parse(response.body());
        }

        //=======================================
        /**
         * Write a conversation as a JSON array of {"role", "content"} objects.
         *
         * @param conversation the conversation
         * @return the JSON text
         */
        static String messages(List<Message> conversation) {
            StringBuilder sb = new StringBuilder("[");
            for (Message message : conversation) {
                if (sb.length() > 1) sb.append(',');
                sb.append("{\"role\":").append(Json.quote(message.role())).append(",\"content\":")
                  .append(Json.quote(message.content())).append('}');
            }
            return sb.append(']').toString();
        }
    }

    /**
     * A client for Ollama's own chat interface.
     */
    final class Ollama extends Http {
        //=======================================
        /**
         * Make an Ollama client.
         *
         * @param model the model's name
         * @param url the server's address
         * @param timeout the time limit of each request
         */
        Ollama(String model, String url, Duration timeout) { super(model, url, timeout); }

        //=======================================
        /**
         * Send a conversation to the Ollama server.
         *
         * @param conversation the conversation
         * @return the model's reply, without any thinking section
         * @throws IOException if the server fails or its reply has no message
         */
        @Override public String chat(List<Message> conversation) throws IOException {
            String body = "{\"model\":" + Json.quote(model) + ",\"stream\":false,\"options\":{\"temperature\":0},"
                          + "\"messages\":" + messages(conversation) + "}";
            Object reply = Json.get(post("/api/chat", body, Map.of()), "message", "content");
            if (!(reply instanceof String text)) throw new IOException("unexpected reply from Ollama");
            return stripThinking(text);
        }

        //=======================================
        /**
         * Describe the client, for messages.
         *
         * @return "Ollama MODEL at URL"
         */
        @Override public String describe() { return "Ollama " + model + " at " + url; }
    }

    /**
     * A client for the OpenAI chat-completions interface, as served by llama.cpp, LM Studio,
     * vLLM and others. The environment variable LLM_API_KEY, if set, is sent as the key.
     */
    final class OpenAi extends Http {
        //=======================================
        /**
         * Make a client for an OpenAI-compatible server.
         *
         * @param model the model's name
         * @param url the server's address
         * @param timeout the time limit of each request
         */
        OpenAi(String model, String url, Duration timeout) { super(model, url, timeout); }

        //=======================================
        /**
         * Send a conversation to the OpenAI-compatible server.
         *
         * @param conversation the conversation
         * @return the model's reply, without any thinking section
         * @throws IOException if the server fails or its reply has no message
         */
        @Override public String chat(List<Message> conversation) throws IOException {
            String body = "{\"model\":" + Json.quote(model) + ",\"temperature\":0,\"messages\":" + messages(conversation) + "}";
            String key = System.getenv("LLM_API_KEY");
            Map<String, String> headers = key == null || key.isBlank() ? Map.of() : Map.of("Authorization", "Bearer " + key);
            Object reply = Json.get(post("/v1/chat/completions", body, headers), "choices", 0, "message", "content");
            if (!(reply instanceof String text)) throw new IOException("unexpected reply from " + url);
            return stripThinking(text);
        }

        //=======================================
        /**
         * Describe the client, for messages.
         *
         * @return the server's address and the model's name
         */
        @Override public String describe() { return "OpenAI-compatible server " + url + " (model " + model + ")"; }
    }

    /**
     * A client that runs a local program for each request: the conversation as text on its
     * standard input, the reply on its standard output.
     */
    final class Command implements LlmClient {
        final String command;
        final Duration timeout;

        //=======================================
        /**
         * Make a client that runs a program.
         *
         * @param command the command line, run by the system shell
         * @param timeout the time limit of each run
         */
        Command(String command, Duration timeout) { this.command = command; this.timeout = timeout; }

        //=======================================
        /**
         * Run the program with the conversation as plain text: the system message, then each user
         * turn, with the model's earlier replies marked "Output:", ending with "Output:". Side
         * effect: runs the program as a separate process, which is killed if it runs too long.
         *
         * @param conversation the conversation
         * @return the program's output after the last "Output:" it printed (so that a program
         *         that repeats its input works), without any thinking section
         * @throws IOException if the program cannot be run, runs too long, fails, or the wait is
         *         interrupted
         */
        @Override public String chat(List<Message> conversation) throws IOException {
            StringBuilder prompt = new StringBuilder();
            for (Message message : conversation) {
                switch (message.role()) {
                    case "system" -> prompt.append(message.content()).append("\n\n");
                    case "user" -> prompt.append(message.content()).append("\n");
                    default -> prompt.append("Output: ").append(message.content()).append("\n\n");
                }
            }
            prompt.append("Output:");
            boolean windows = System.getProperty("os.name").toLowerCase().startsWith("win");
            ProcessBuilder builder = windows ? new ProcessBuilder("cmd", "/c", command) : new ProcessBuilder("sh", "-c", command);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process proc = builder.start();
            // read the output while the prompt is written, so that neither side waits for the other
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> { try { proc.getInputStream().transferTo(out); } catch (IOException ignored) {} });
            reader.start();
            try (Writer writer = new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8)) {
                writer.write(prompt.toString());
            } catch (IOException closed) {
                // the program need not read the prompt (a fixed reply): it may have closed its input
            }
            try {
                if (!proc.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                    throw new IOException("LLM command timed out after " + timeout.toSeconds() + " s");
                }
                reader.join(5000);
            } catch (InterruptedException error) {
                proc.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", error);
            }
            if (proc.exitValue() != 0) throw new IOException("LLM command exited with status " + proc.exitValue());
            String text = stripThinking(out.toString(StandardCharsets.UTF_8));
            // a program that echoes its prompt: keep what follows the last "Output:"
            int pos = text.lastIndexOf("Output:");
            return pos >= 0 ? text.substring(pos + 7).trim() : text;
        }

        //=======================================
        /**
         * Describe the client, for messages.
         *
         * @return "command CMD"
         */
        @Override public String describe() { return "command " + command; }
    }

    //=======================================
    /**
     * Print the command line options of this interface.
     */
    static void showHelp() {

        System.out.println("LlmClient interface: chat with a large language model running on this machine");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  d <spec> - describe the client a specification gives");
        System.out.println("      (ollama:MODEL, openai:MODEL, command:CMD or frontier:MODEL)");
        System.out.println("  c <spec> \"<message>\" - send one user message and print the reply");
        System.out.println("  s \"<text>\" - print the text without a <think>...</think> section");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws IOException if the model cannot be reached
     */
    static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-d" -> System.out.println(of(args[1], null, Duration.ofSeconds(120)).describe());
            case "-c" -> {
                if (args.length < 3) { showHelp(); return; }
                LlmClient client = of(args[1], null, Duration.ofSeconds(120));
                System.out.println(client.chat(List.of(new Message("user", args[2]))));
            }
            case "-s" -> System.out.println(stripThinking(args[1]));
            default -> showHelp();
        }
    }
}
