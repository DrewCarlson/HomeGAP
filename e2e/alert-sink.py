# A stand-in for the places that the alerts go to, for the end-to-end harness: a webhook service
# on port 8080 and a mail server on port 1025 (plain SMTP, no login). It keeps what it gets.
#   GET /messages     the webhook requests        GET /mails     the mails
#   DELETE /messages  forgets both
import http.server
import json
import socketserver
import threading

MESSAGES = []
MAILS = []


class Sink(http.server.BaseHTTPRequestHandler):
    def answer(self, body, status=200):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        text = self.rfile.read(length).decode("utf-8", "replace")
        try:
            body = json.loads(text)
        except ValueError:
            body = text
        MESSAGES.append({"path": self.path, "headers": dict(self.headers), "body": body})
        print("POST", self.path, text[:200], flush=True)
        self.answer({"ok": True})

    def do_GET(self):
        self.answer(MAILS if self.path.startswith("/mails") else MESSAGES)

    def do_DELETE(self):
        MESSAGES.clear()
        MAILS.clear()
        self.answer({"ok": True})

    def log_message(self, *args):
        pass


class Smtp(socketserver.StreamRequestHandler):
    """The few commands of SMTP that a client needs to hand over one mail."""

    def say(self, line):
        self.wfile.write((line + "\r\n").encode())

    def handle(self):
        self.say("220 alert-sink ready")
        sender, receivers = "", []
        while True:
            line = self.rfile.readline().decode("utf-8", "replace")
            if not line:
                return
            command = line.strip()
            upper = command.upper()
            if upper.startswith(("EHLO", "HELO")):
                self.say("250 alert-sink")
            elif upper.startswith("MAIL FROM:"):
                sender, receivers = command[10:].strip(), []
                self.say("250 ok")
            elif upper.startswith("RCPT TO:"):
                receivers.append(command[8:].strip())
                self.say("250 ok")
            elif upper == "DATA":
                self.say("354 end with a line that has one dot")
                lines = []
                while True:
                    data = self.rfile.readline().decode("utf-8", "replace")
                    if not data or data.rstrip("\r\n") == ".":
                        break
                    lines.append(data.rstrip("\r\n"))
                headers = {}
                for header in lines:
                    if not header:
                        break
                    name, _, value = header.partition(":")
                    headers[name.strip()] = value.strip()
                MAILS.append({"from": sender, "to": receivers, "headers": headers, "text": "\n".join(lines)})
                print("MAIL", headers.get("Subject"), flush=True)
                self.say("250 ok")
            elif upper == "QUIT":
                self.say("221 bye")
                return
            else:
                self.say("250 ok")


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class MailServer(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = True


threading.Thread(target=MailServer(("0.0.0.0", 1025), Smtp).serve_forever, daemon=True).start()
Server(("0.0.0.0", 8080), Sink).serve_forever()
