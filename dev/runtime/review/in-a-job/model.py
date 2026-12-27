"""A stand-in for both models' servers: asks the agent for one shell command (codex: the file COMMAND names, command.sh
where none; claude: a grep), then answers {"verdict":"stands"} — or, asked by codex in the schema of a review's judge or lens,
that every claim it was asked about holds, or that there is no defect. Prints, a line each, what the command answered:
RESULT <its text as JSON>, and what was asked: ASKED <the schema's properties>."""
import json, os, re
from http.server import BaseHTTPRequestHandler, HTTPServer
CMD = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), os.environ.get("COMMAND", "command.sh"))).read().replace("CLUTCH", os.environ.get("CLUTCH", ""))


def answer(r):
    """What codex's request `r` is answered with, by the schema it asks for."""
    asked = ((((r.get("text") or {}).get("format") or {}).get("schema") or {}).get("properties")) or {}
    print("ASKED", *sorted(asked), flush=True)
    if "defects" in asked:
        return {"defects": []}
    if "verdicts" not in asked:
        return {"verdict": "stands"}
    prompt = "\n".join(c.get("text", "") for i in r["input"] if i.get("role") == "user" and isinstance(i.get("content"), list) for c in i["content"])
    verdicts, aspect = [], None
    for line in prompt.splitlines():
        if line.startswith("## "):
            aspect = {"FORM": "form", "TRUTH": "truth", "ARGUMENTS": "truth"}.get(line[3:].split(" ")[0])
        m = re.match(r"- `([^`]+)`: ", line)
        if m and aspect:
            verdicts.append({"id": m.group(1), "aspect": aspect, "verdict": "holds", "reason": "the stand-in says so"})
    return {"verdicts": verdicts}


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        self.send_response(404)
        self.end_headers()

    def stream(self, events):
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.end_headers()
        for kind, data in events:
            self.wfile.write(("event: %s\ndata: %s\n\n" % (kind, json.dumps(dict(data, type=kind)))).encode())

    def do_POST(self):
        r = json.loads(self.rfile.read(int(self.headers.get("content-length", 0))))
        (self.claude if "/messages" in self.path else self.codex)(r)

    def claude(self, r):
        names = [t.get("name") for t in r.get("tools", [])]
        outs = [c for m in r["messages"] if isinstance(m["content"], list) for c in m["content"] if c.get("type") == "tool_result"]
        if outs:
            print("RESULT", json.dumps(outs[-1].get("content")), flush=True)

        def use(i, name, given):
            return "tool_use", {"type": "tool_use", "id": i, "name": name, "input": {}}, {"type": "input_json_delta", "partial_json": json.dumps(given)}
        if "Bash" in names and not outs:
            why, block, delta = use("t1", "Bash", {"command": "grep -n read a.txt"})
        elif "StructuredOutput" in names and len(outs) < 2:
            why, block, delta = use("t2", "StructuredOutput", {"verdict": "stands"})
        else:
            why, block, delta = "end_turn", {"type": "text", "text": ""}, {"type": "text_delta", "text": "done"}
        self.stream([("message_start", {"message": {"id": "m", "type": "message", "role": "assistant", "model": r["model"], "content": [],
                                                    "stop_reason": None, "stop_sequence": None, "usage": {"input_tokens": 1, "output_tokens": 1}}}),
                     ("content_block_start", {"index": 0, "content_block": block}), ("content_block_delta", {"index": 0, "delta": delta}),
                     ("content_block_stop", {"index": 0}),
                     ("message_delta", {"delta": {"stop_reason": why, "stop_sequence": None}, "usage": {"output_tokens": 1}}), ("message_stop", {})])

    def codex(self, r):
        outs = [i for i in r["input"] if i.get("type", "").endswith("call_output")]
        names = [t.get("name") or t.get("type") for t in r.get("tools", [])]
        if outs:
            print("RESULT", json.dumps(outs[-1]["output"]), flush=True)
            item = {"type": "message", "role": "assistant", "id": "m1", "content": [{"type": "output_text", "text": json.dumps(answer(r), separators=(",", ":"))}]}
        else:
            shells = {"exec_command": {"cmd": CMD, "yield_time_ms": 20000}, "shell_command": {"command": CMD}, "shell": {"command": ["sh", "-c", CMD]}}
            name = next((n for n in shells if n in names), None)
            if not name:
                print("NO SHELL AMONG", names, flush=True)
                self.send_response(500)
                return self.end_headers()
            item = {"type": "function_call", "id": "f1", "call_id": "c1", "name": name, "arguments": json.dumps(shells[name])}
        usage = {"input_tokens": 5, "input_tokens_details": None, "output_tokens": 5, "output_tokens_details": None, "total_tokens": 10}
        self.stream([("response.created", {"response": {"id": "r"}}), ("response.output_item.done", {"output_index": 0, "item": item}),
                     ("response.completed", {"response": {"id": "r", "usage": usage}})])


HTTPServer(("", 8080), H).serve_forever()
