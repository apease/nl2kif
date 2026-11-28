package englishtokif;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * A chat with a large language model running on this machine. Three ways to
 * reach one:
 * <ul>
 *   <li>{@code ollama:MODEL}: an Ollama server (default http://localhost:11434), its /api/chat;</li>
 *   <li>{@code openai:MODEL}: any server with the OpenAI chat-completions API, such as
 *       llama.cpp's llama-server, LM Studio, vLLM or LocalAI (default http://localhost:8080),
 *       its /v1/chat/completions;</li>
 *   <li>{@code command:CMD}: a program run once per request, given the whole conversation
 *       as plain text on standard input, whose standard output is the answer
 *       (for example {@code command:llama-cli -m model.gguf -no-cnv --temp 0 -f /dev/stdin}).</li>
 * </ul>
 * Requests use temperature 0, so the same sentence is simplified the same way.
 */
public interface LlmClient {
    /** One turn of a conversation: role is system, user or assistant. */
    record Message(String role, String content) {}

    /** The model's reply to the conversation. */
    String chat(List<Message> messages) throws IOException;

    /** A short description for logs. */
    String describe();

    /**
     * A client from a specification ({@code ollama:llama3.1:8b}, {@code openai:qwen2.5-7b-instruct},
     * {@code command:...}); url overrides the server's default address (null: the default).
     */
    static LlmClient of(String spec, String url, Duration timeout) {
        int c = spec.indexOf(':');
        String kind = c < 0 ? spec : spec.substring(0, c);
        String rest = c < 0 ? "" : spec.substring(c + 1);
        return switch (kind.toLowerCase()) {
            case "ollama" -> new Ollama(rest.isEmpty() ? "llama3.1:8b" : rest,
                                        url != null ? url : "http://localhost:11434", timeout);
            case "openai" -> new OpenAi(rest.isEmpty() ? "local-model" : rest,
                                        url != null ? url : "http://localhost:8080", timeout);
            case "command" -> {
                if (rest.isBlank()) throw new IllegalArgumentException("command: needs a command line");
                yield new Command(rest, timeout);
            }
            default -> throw new IllegalArgumentException(
                "unknown LLM kind \"" + kind + "\": use ollama:MODEL, openai:MODEL or command:CMD");
        };
    }

    /** The reply without a reasoning model's <think>...</think> section. */
    static String stripThinking(String s) {
        return s == null ? "" : s.replaceAll("(?s)<think>.*?</think>", "").trim();
    }

    /** Shared HTTP plumbing. Local servers only: no proxy. */
    abstract class Http implements LlmClient {
        final String model, url;
        final Duration timeout;
        final HttpClient http;

        Http(String model, String url, Duration timeout) {
            this.model = model;
            this.url = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            this.timeout = timeout;
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                                  .proxy(HttpClient.Builder.NO_PROXY).build();
        }

        Object post(String path, String body, Map<String, String> headers) throws IOException {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url + path)).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            headers.forEach(b::header);
            HttpResponse<String> r;
            try {
                r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (java.net.ConnectException e) {
                throw new IOException("no LLM server at " + url + " (is it running?)", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
            if (r.statusCode() / 100 != 2)
                throw new IOException("LLM server " + url + path + " answered " + r.statusCode() + ": "
                                      + r.body().substring(0, Math.min(300, r.body().length())));
            return Json.parse(r.body());
        }

        static String messages(List<Message> ms) {
            StringBuilder sb = new StringBuilder("[");
            for (Message m : ms) {
                if (sb.length() > 1) sb.append(',');
                sb.append("{\"role\":").append(Json.quote(m.role())).append(",\"content\":")
                  .append(Json.quote(m.content())).append('}');
            }
            return sb.append(']').toString();
        }
    }

    /** Ollama's native chat API. */
    final class Ollama extends Http {
        Ollama(String model, String url, Duration timeout) { super(model, url, timeout); }

        @Override public String chat(List<Message> ms) throws IOException {
            String body = "{\"model\":" + Json.quote(model) + ",\"stream\":false,\"options\":{\"temperature\":0},"
                          + "\"messages\":" + messages(ms) + "}";
            Object reply = Json.get(post("/api/chat", body, Map.of()), "message", "content");
            if (!(reply instanceof String s)) throw new IOException("unexpected reply from Ollama");
            return stripThinking(s);
        }

        @Override public String describe() { return "Ollama " + model + " at " + url; }
    }

    /** The OpenAI chat-completions API, as served by llama.cpp, LM Studio, vLLM and others. */
    final class OpenAi extends Http {
        OpenAi(String model, String url, Duration timeout) { super(model, url, timeout); }

        @Override public String chat(List<Message> ms) throws IOException {
            String body = "{\"model\":" + Json.quote(model) + ",\"temperature\":0,\"messages\":" + messages(ms) + "}";
            String key = System.getenv("LLM_API_KEY");
            Map<String, String> h = key == null || key.isBlank() ? Map.of() : Map.of("Authorization", "Bearer " + key);
            Object reply = Json.get(post("/v1/chat/completions", body, h), "choices", 0, "message", "content");
            if (!(reply instanceof String s)) throw new IOException("unexpected reply from " + url);
            return stripThinking(s);
        }

        @Override public String describe() { return "OpenAI-compatible server " + url + " (model " + model + ")"; }
    }

    /** A local program: the conversation as text on stdin, the reply on stdout. */
    final class Command implements LlmClient {
        final String command;
        final Duration timeout;

        Command(String command, Duration timeout) { this.command = command; this.timeout = timeout; }

        @Override public String chat(List<Message> ms) throws IOException {
            StringBuilder prompt = new StringBuilder();
            for (Message m : ms) {
                switch (m.role()) {
                    case "system" -> prompt.append(m.content()).append("\n\n");
                    case "user" -> prompt.append(m.content()).append("\n");
                    default -> prompt.append("Output: ").append(m.content()).append("\n\n");
                }
            }
            prompt.append("Output:");
            boolean windows = System.getProperty("os.name").toLowerCase().startsWith("win");
            ProcessBuilder pb = windows ? new ProcessBuilder("cmd", "/c", command) : new ProcessBuilder("sh", "-c", command);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            try (Writer w = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8)) {
                w.write(prompt.toString());
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> { try { p.getInputStream().transferTo(out); } catch (IOException ignored) {} });
            reader.start();
            try {
                if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                    throw new IOException("LLM command timed out after " + timeout.toSeconds() + " s");
                }
                reader.join(5000);
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
            if (p.exitValue() != 0) throw new IOException("LLM command exited with status " + p.exitValue());
            String text = stripThinking(out.toString(StandardCharsets.UTF_8));
            // a program that echoes its prompt: keep what follows the last "Output:"
            int k = text.lastIndexOf("Output:");
            return k >= 0 ? text.substring(k + 7).trim() : text;
        }

        @Override public String describe() { return "command " + command; }
    }
}
