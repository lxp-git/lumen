"""Tests for lumen.py that need no device: parsing helpers and the WebSocket / CDP client
against an in-process fake server.

    python3 -m unittest discover -s plugins/lumen/tests
"""

import base64
import contextlib
import hashlib
import importlib.util
import io
import json
import os
import socket
import struct
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SPEC = importlib.util.spec_from_file_location(
    "lumen", os.path.join(HERE, "..", "skills", "lumen", "scripts", "lumen.py"))
lumen = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(lumen)

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


class FakeCdpServer(threading.Thread):
    """Accepts one WebSocket client and answers each JSON-RPC call via `handler`."""

    def __init__(self, handler):
        super().__init__(daemon=True)
        self.handler = handler
        self.listener = socket.socket()
        self.listener.bind(("127.0.0.1", 0))
        self.listener.listen(1)
        self.port = self.listener.getsockname()[1]
        self.received = []

    def run(self):
        conn, _ = self.listener.accept()
        self.listener.close()
        head = b""
        while b"\r\n\r\n" not in head:
            head += conn.recv(4096)
        key = [l.split(b":", 1)[1].strip() for l in head.split(b"\r\n")
               if l.lower().startswith(b"sec-websocket-key")][0]
        accept = base64.b64encode(hashlib.sha1(key + GUID.encode()).digest())
        conn.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                     b"Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + b"\r\n\r\n")
        buf = b""
        while True:
            frame, buf = self._read_frame(conn, buf)
            if frame is None:
                break
            opcode, payload = frame
            if opcode == 0x8:
                break
            if opcode == 0xA:  # pong to our ping
                self.received.append(("pong", payload))
                continue
            msg = json.loads(payload)
            self.received.append(msg)
            for out in self.handler(msg):
                if isinstance(out, tuple):  # ("sleep", seconds)
                    time.sleep(out[1])
                else:
                    conn.sendall(out)
        conn.close()

    @staticmethod
    def _read_frame(conn, buf):
        def need(n):
            nonlocal buf
            while len(buf) < n:
                chunk = conn.recv(65536)
                if not chunk:
                    raise EOFError
                buf += chunk
        try:
            need(2)
            opcode, n = buf[0] & 0x0F, buf[1] & 0x7F
            assert buf[1] & 0x80, "client frames must be masked"
            off = 2
            if n == 126:
                need(4)
                n, off = struct.unpack(">H", buf[2:4])[0], 4
            elif n == 127:
                need(10)
                n, off = struct.unpack(">Q", buf[2:10])[0], 10
            need(off + 4 + n)
            mask = buf[off:off + 4]
            payload = bytes(b ^ mask[i % 4] for i, b in enumerate(buf[off + 4:off + 4 + n]))
            return (opcode, payload), buf[off + 4 + n:]
        except EOFError:
            return None, buf


def server_frame(opcode, payload, fin=True):
    """Unmasked server-to-client frame, any length."""
    head = bytes([(0x80 if fin else 0) | opcode])
    n = len(payload)
    if n < 126:
        head += bytes([n])
    elif n < 65536:
        head += bytes([126]) + struct.pack(">H", n)
    else:
        head += bytes([127]) + struct.pack(">Q", n)
    return head + payload


def reply(msg, result):
    return server_frame(0x1, json.dumps({"id": msg["id"], "result": result}).encode())


class CdpClientTest(unittest.TestCase):
    def connect(self, handler):
        server = FakeCdpServer(handler)
        server.start()
        client = lumen.Cdp.__new__(lumen.Cdp)  # skip adb discovery
        client.ws = lumen.WebSocket("127.0.0.1", server.port, lumen.CDP_PATH, 5)
        client.timeout = 5
        client.next_id = 0
        client.events = []
        return server, client

    def test_call_returns_matching_result_and_keeps_events(self):
        def handler(msg):
            event = server_frame(0x1, json.dumps({"method": "Log.entryAdded", "params": {}}).encode())
            return [event, reply(msg, {"ok": msg["method"]})]

        server, client = self.connect(handler)
        self.assertEqual({"ok": "Lumen.getStatus"}, client.call("Lumen.getStatus"))
        self.assertEqual(["Log.entryAdded"], [e["method"] for e in client.events])
        client.ws.close()

    def test_ui_reports_disabled_dom_instead_of_crashing(self):
        # Without a DOM domain the agent stub-acknowledges DOM.getDocument with {}.
        server, client = self.connect(lambda msg: [reply(msg, {})])
        args = lumen.build_parser().parse_args(["ui"])
        with self.assertRaisesRegex(lumen.LumenError, "turned off"):
            lumen.cmd_ui(client, args)
        client.ws.close()

    def test_large_and_fragmented_messages(self):
        big = "x" * 200_000  # 64-bit length on the wire

        def handler(msg):
            if msg["method"] == "Big.get":
                return [reply(msg, {"body": big})]
            body = json.dumps({"id": msg["id"], "result": {"parts": 3}}).encode()
            third = len(body) // 3
            return [server_frame(0x1, body[:third], fin=False),
                    server_frame(0x9, b"ping"),  # control frame between fragments
                    server_frame(0x0, body[third:2 * third], fin=False),
                    server_frame(0x0, body[2 * third:])]

        server, client = self.connect(handler)
        self.assertEqual(big, client.call("Big.get")["body"])
        self.assertEqual({"parts": 3}, client.call("Fragmented.get"))
        time.sleep(0.1)
        self.assertIn(("pong", b"ping"), server.received)
        client.ws.close()

    def test_large_client_payload_is_masked_with_extended_length(self):
        server, client = self.connect(lambda msg: [reply(msg, {"len": len(msg["params"]["q"])})])
        self.assertEqual({"len": 70_000}, client.call("Echo.len", {"q": "y" * 70_000}))
        client.ws.close()

    def test_timeout_mid_frame_keeps_the_stream_usable(self):
        def handler(msg):
            whole = reply(msg, {"after": "pause"})
            return [whole[:5], ("sleep", 0.5), whole[5:]]

        server, client = self.connect(handler)
        client.ws.send(json.dumps({"id": 1, "method": "Slow.get", "params": {}}))
        client.ws.sock.settimeout(0.2)
        with self.assertRaises(socket.timeout):
            client.ws.recv()  # only a partial frame so far
        client.ws.sock.settimeout(5)
        self.assertEqual({"after": "pause"}, json.loads(client.ws.recv())["result"])
        client.ws.close()

    def test_session_flag_reaches_the_agent(self):
        sessions = {"session-4242-1792722723387": {"requests": [], "total": 0}}

        def handler(msg):
            params = msg["params"]
            if msg["method"] == "Lumen.listRequests":
                return [reply(msg, sessions.get(params.get("sessionId"), {"error": "unknown-session"}))]
            return [reply(msg, {"error": "not-found"} if params.get("sessionId") != "session-4242-1"
                            else {"id": params["requestId"]})]

        server, client = self.connect(handler)
        parse = lumen.build_parser().parse_args
        with contextlib.redirect_stdout(io.StringIO()):
            lumen.cmd_net(client, parse(["--json", "net", "--session", "session-4242-1792722723387"]))
        with self.assertRaisesRegex(lumen.LumenError, "no session"):
            lumen.cmd_net(client, parse(["net", "--session", "session-1-1"]))
        with self.assertRaisesRegex(lumen.LumenError, "no captured request"):
            lumen.cmd_req(client, parse(["req", "4242.7", "--session", "session-9-9"]))
        sent = [m["params"] for m in server.received if isinstance(m, dict)]
        self.assertEqual("session-4242-1792722723387", sent[0]["sessionId"])
        self.assertEqual({"requestId": "4242.7", "sessionId": "session-9-9", "maxBodyChars": 20000,
                          "maxFrames": 100}, sent[2])
        client.ws.close()

    def test_ws_send_waits_for_the_reply_and_old_agents_explain_themselves(self):
        frames = [{"time": 900, "dir": "recv", "payload": "before", "opcode": 1, "truncated": False},
                  {"time": 1000, "dir": "send", "payload": "{\"action\":\"test\"}", "opcode": 1,
                   "truncated": False},
                  {"time": 1040, "dir": "recv", "payload": "{\"ok\":true}", "opcode": 1,
                   "truncated": False}]

        def handler(msg):
            method, params = msg["method"], msg["params"]
            if method == "Lumen.sendWebSocketFrame":
                return [reply(msg, {"id": "4242.17", "url": "wss://x/chat", "binary": False,
                                    "bytes": len(params["text"]), "sentAt": 1000})]
            if method == "Lumen.getRequest":
                return [reply(msg, {"id": params["requestId"], "frames": frames})]
            if method == "Lumen.closeWebSocket":
                return [reply(msg, {"error": "no open WebSocket"})]
            return [reply(msg, {})]  # an agent without these methods acks them with {}

        server, client = self.connect(handler)
        parse = lumen.build_parser().parse_args
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            lumen.cmd_ws(client, parse(["ws", "send", "--url", "chat", '{"action":"test"}',
                                        "--wait", "0.01"]))
        lines = out.getvalue().splitlines()
        self.assertEqual("sent 17-byte text frame to 4242.17 wss://x/chat", lines[0])
        self.assertEqual(["send", "recv"], [l.split()[1] for l in lines[1:]])  # not "before"
        sent = [m["params"] for m in server.received if isinstance(m, dict)]
        self.assertEqual({"urlContains": "chat", "text": '{"action":"test"}'}, sent[0])
        with self.assertRaisesRegex(lumen.LumenError, "no open WebSocket"):
            lumen.cmd_ws(client, parse(["ws", "close", "--id", "4242.17"]))
        with self.assertRaisesRegex(lumen.LumenError, "cannot list open WebSockets;"):
            lumen.cmd_ws(client, parse(["ws"]))
        client.ws.close()

    def test_ws_push_reports_what_the_app_did_and_encodes_socket_io_events(self):
        frames = [{"time": 1900, "dir": "recv", "payload": "before", "opcode": 1, "truncated": False},
                  {"time": 2000, "dir": "recv", "payload": "{\"type\":\"notice\"}", "opcode": 1,
                   "truncated": False, "pushed": True},
                  {"time": 2050, "dir": "send", "payload": "{\"ack\":1}", "opcode": 1,
                   "truncated": False}]

        def handler(msg):
            method, params = msg["method"], msg["params"]
            if method == "Lumen.pushWebSocketFrame":
                if params["text"] == "{oops":
                    return [reply(msg, {"error": "the app's listener threw org.json.JSONException: x",
                                        "appException": "org.json.JSONException: x"})]
                return [reply(msg, {"id": "4242.17", "url": "wss://x/chat", "binary": False,
                                    "bytes": len(params["text"]), "pushedAt": 2000,
                                    "delivery": "delivered"})]
            if method == "Lumen.getRequest":
                return [reply(msg, {"id": params["requestId"], "frames": frames})]
            return [reply(msg, {})]

        server, client = self.connect(handler)
        parse = lumen.build_parser().parse_args
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            lumen.cmd_ws(client, parse(["ws", "push", "--url", "chat", '{"type":"notice"}',
                                        "--wait", "0.01"]))
            lumen.cmd_ws(client, parse(["ws", "push", "--event", "chat message", '{"text":"hi"}', "2"]))
        lines = out.getvalue().splitlines()
        self.assertEqual("pushed 17-byte text frame to the app on 4242.17 wss://x/chat", lines[0])
        self.assertEqual(["recv [pushed]", "send"], [" ".join(l.split()[1:-1]) for l in lines[1:3]])
        self.assertEqual('frame: 42["chat message",{"text":"hi"},2]', lines[-1])
        sent = [m["params"] for m in server.received if isinstance(m, dict)]
        self.assertEqual({"urlContains": "chat", "text": '{"type":"notice"}'}, sent[0])
        self.assertEqual({"text": '42["chat message",{"text":"hi"},2]', "socketIo": True}, sent[-1])
        with self.assertRaisesRegex(lumen.LumenError, "the app's listener threw org.json.JSONException"):
            lumen.cmd_ws(client, parse(["ws", "push", "{oops"]))
        with self.assertRaisesRegex(lumen.LumenError, "give one PAYLOAD"):
            lumen.cmd_ws(client, parse(["ws", "push", "a", "b"]))
        with self.assertRaisesRegex(lumen.LumenError, "JSON values"):
            lumen.cmd_ws(client, parse(["ws", "push", "--event", "chat", "not json"]))
        with self.assertRaisesRegex(lumen.LumenError, "'connect' is reserved"):
            lumen.cmd_ws(client, parse(["ws", "send", "--event", "connect"]))
        client.ws.close()

    def test_kv_writes_report_storage_errors_from_new_and_old_agents(self):
        def event(method, params):
            return server_frame(0x1, json.dumps({"method": method, "params": params}).encode())

        def handler(msg):
            key = msg["params"].get("key")
            frames = [reply(msg, {})]
            if key == "new":
                frames.append(event("Log.entryAdded", {"entry": {
                    "source": "storage", "level": "error", "text": "Failed to remove new",
                    "timestamp": 1}}))
            elif key == "old":
                frames.append(event("Console.messageAdded", {"message": {
                    "source": "storage", "level": "error", "text": "Failed to set old"}}))
            elif key == "fine":  # a logcat line from the app is not Lumen refusing the write
                frames.append(event("Log.entryAdded", {"entry": {
                    "source": "other", "level": "error", "text": "E/App: boom", "timestamp": 1}}))
            return frames

        server, client = self.connect(handler)
        parse = lumen.build_parser().parse_args
        with self.assertRaisesRegex(lumen.LumenError, "Failed to remove new"):
            lumen.cmd_kv(client, parse(["kv", "rm", "new"]))
        client.events.clear()
        with self.assertRaisesRegex(lumen.LumenError, "Failed to set old"):
            lumen.cmd_kv(client, parse(["kv", "set", "old", "1"]))
        client.events.clear()
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            lumen.cmd_kv(client, parse(["kv", "set", "fine", "1"]))
        self.assertEqual("ok", out.getvalue().strip())
        client.ws.close()

    def test_ws_push_on_an_old_agent_explains_itself(self):
        server, client = self.connect(lambda msg: [reply(msg, {})])
        parse = lumen.build_parser().parse_args
        with self.assertRaisesRegex(lumen.LumenError, "cannot push WebSocket frames;"):
            lumen.cmd_ws(client, parse(["ws", "push", "hi"]))
        with self.assertRaisesRegex(lumen.LumenError, "cannot send WebSocket frames;"):
            lumen.cmd_ws(client, parse(["ws", "send", "hi"]))
        with self.assertRaisesRegex(lumen.LumenError, "cannot close WebSockets;"):
            lumen.cmd_ws(client, parse(["ws", "close", "--id", "1.2"]))
        client.ws.close()

    def test_socket_io_event_arguments_must_be_json(self):
        self.assertEqual('42["score",1.5,{"a":[null]},"NaN"]',
                         lumen.socket_io_event("score", ["1.5", '{"a": [null]}', '"NaN"']))
        # Python's json reads these, but they are not JSON: the app's parser would reject the frame.
        for arg in ("NaN", "-Infinity", '{"a": NaN}', "[1, Infinity]", "1e999"):
            with self.assertRaises(lumen.LumenError) as raised:
                lumen.socket_io_event("score", ["1", arg])
            self.assertTrue(str(raised.exception).endswith("no NaN or Infinity; got " + arg),
                            str(raised.exception))

    def test_error_reply_raises(self):
        def handler(msg):
            return [server_frame(0x1, json.dumps(
                {"id": msg["id"], "error": {"code": -32601, "message": "nope"}}).encode())]

        server, client = self.connect(handler)
        with self.assertRaisesRegex(lumen.LumenError, "nope"):
            client.call("Missing.method")
        client.ws.close()


class HelpersTest(unittest.TestCase):
    def test_socket_names(self):
        m = lumen.SOCKET_RE.search("0000: 00000002 ... @lumen_com.example.app_devtools_remote")
        self.assertEqual("com.example.app", m.group(2))
        m = lumen.SOCKET_RE.search("@lumen_com.example.app:remote_10_devtools_remote")
        self.assertEqual("com.example.app:remote_10", m.group(2))
        self.assertIsNone(lumen.SOCKET_RE.search("@chrome_devtools_remote"))

    def test_process_matching(self):
        match = lumen.process_matches
        self.assertTrue(match("com.example.app", "com.example.app"))
        self.assertTrue(match("com.example.app:remote", "com.example.app"))
        self.assertTrue(match("com.example.app_10", "com.example.app"))      # user 10
        self.assertTrue(match("com.example.app:sync_10", "com.example.app"))
        self.assertTrue(match("com.foo.bar_2", "com.foo.bar_2"))             # package ends in _2
        self.assertFalse(match("com.example.application", "com.example.app"))
        self.assertFalse(match("com.other", "com.example.app"))

    def test_parse_since(self):
        now = time.time() * 1000
        self.assertAlmostEqual(now - 600_000, lumen.parse_since("10m"), delta=2_000)
        self.assertAlmostEqual(now - 90_000, lumen.parse_since("90s"), delta=2_000)
        self.assertEqual(1234.0, lumen.parse_since("1234"))
        self.assertIsNone(lumen.parse_since(None))

    def test_parser_accepts_documented_commands(self):
        parser = lumen.build_parser()
        for argv in (["targets"], ["net", "--failed", "--url", "api"], ["req", "1.2"],
                     ["logs", "--level", "warning", "--exclude", "\tat "],
                     ["kv", "set", "SharedPreferences / a / b", "1"],
                     ["db", "sql", "app.db", "SELECT 1"], ["mock", "clear", "--source", "runtime"],
                     ["mock", "add", "--url-glob", "*x*", "--header", "A: b"], ["ui", "--depth", "3"],
                     ["har", "--no-bodies"], ["cdp", "Page.enable", "{}"], ["sessions"],
                     ["net", "--session", "session-1-2"], ["req", "1.2", "--session", "1-2"],
                     ["body", "1.2", "--session", "1-2", "-o", "x"],
                     ["har", "--session", "session-1-2"], ["ws"], ["ws", "list"],
                     ["ws", "send", "hello"], ["ws", "send", "--id", "1.2", "--wait", "2", "{}"],
                     ["ws", "send", "--url", "chat", "--base64", "AQID"],
                     ["ws", "close", "--url", "chat", "--code", "4000", "--reason", "bye"],
                     ["ws", "push", "hi"], ["ws", "push", "--url", "chat", "--wait", "1", "{}"],
                     ["ws", "push", "--event", "chat", "{}", "2"], ["ws", "send", "--event", "refresh"]):
            parser.parse_args(argv)


if __name__ == "__main__":
    unittest.main()
