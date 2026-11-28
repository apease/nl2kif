# A stand-in for a local LLM server (Ollama and OpenAI-compatible APIs) with canned answers, for testing
# --llm without a model: python3 tools/mock_llm_server.py 11434   (or 8080 for openai:)
import json, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
CANNED = {
  "The tall man who lives next door gave his daughter a shiny new bicycle yesterday.":
     ["A man gave a girl a new bicycle yesterday and the man is tall and the man is a parent of the girl."],
  "Narendra Modi, India's prime minister, quickly approved the controversial bill.":
     ["Narendra Modi approved the bill quickly.", "Narendra Modi approved the bill."],
  "She was bitten by a dog while she was walking to school.":
     ["A dog bit a woman and the woman was walking to a school."],
  "Because she was hungry, Mary ate an apple.":
     ["Output: \"Mary was hungry and Mary ate an apple.\""],
  # a question: the first answer turns it into a statement (rejected), the second keeps it a question
  "Where exactly was it that Adam flew off to?":
     ["Adam flew to a place.", "Where did Adam fly?"],
  "A saw is a tool used to cut things.":
     ["A saw is a tool. A saw is used to cut things."],
  "Unparseable gibberish florbs the wug.":
     ["The wug florbs gibberish.", "Gibberish florbs.", "Florbs."],
}
class H(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        msgs = body["messages"]
        assert msgs[0]["role"] == "system" and "restricted English" in msgs[0]["content"]
        inp = msgs[1]["content"].rsplit("Input: ", 1)[-1]
        turn = (len(msgs) - 2) // 2
        answers = CANNED.get(inp, ["I cannot rewrite that."])
        ans = answers[min(turn, len(answers) - 1)]
        sys.stderr.write(f"[mock] {self.path} turn {turn}: {inp!r} -> {ans!r}\n")
        if self.path == "/api/chat":
            out = {"model": body["model"], "message": {"role": "assistant", "content": ans}, "done": True}
        else:
            out = {"choices": [{"index": 0, "message": {"role": "assistant", "content": "<think>hmm</think>" + ans}}]}
        data = json.dumps(out).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)
    def do_GET(self):
        # Ollama's model list, used as a health check
        data = json.dumps({"models": [{"name": "llama3.1:8b"}]}).encode()
        self.send_response(200 if self.path == "/api/tags" else 404)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)
    def log_message(self, *a): pass
HTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
