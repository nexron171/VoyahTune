"""Serve the desktop fake ADB fixture to the Android instrumented tests."""

import base64
import hmac
import json
import os
import subprocess
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory

from integration import InstallerTests, PAYLOAD


token = os.environ["VOYAH_MOCK_TOKEN"]
fixture = InstallerTests()
fixture.setUp()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def do_POST(self):
        if self.path != "/adb" or not hmac.compare_digest(self.headers.get("Authorization", ""), token):
            self.send_error(403)
            return
        try:
            length = int(self.headers.get("Content-Length", 0))
            if not 0 < length < 8 * 1024 * 1024:
                raise ValueError("request too large")
            result = execute(json.loads(self.rfile.read(length)))
        except Exception as error:
            result = {"error": "MOCK_ADB", "message": str(error)}
        body = json.dumps(result).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def execute(request):
    args = list(request["args"])
    transfer = None
    with TemporaryDirectory(dir=fixture.base) as temp:
        if args[0] in {"push", "install"}:
            index = 1 if args[0] == "push" else -1
            name = Path(args[index]).name
            artifact = PAYLOAD / "common" / name
            if artifact.is_file():
                args[index] = str(artifact)
            else:
                local = Path(temp) / name
                local.write_bytes(base64.b64decode(request["file"], validate=True))
                args[index] = str(local)
        if args[0] == "pull":
            transfer = Path(temp) / "pulled"
            args[2] = str(transfer)

        command = [str(fixture.fixture)]
        if request.get("serial"):
            command.extend(["-s", request["serial"]])
        command.extend(args)
        result = subprocess.run(
            command, input=base64.b64decode(request.get("input", ""), validate=True),
            capture_output=True, timeout=100, env=fixture.env,
        )
        response = {"code": result.returncode, "stdout": result.stdout.decode(errors="replace"),
                    "stderr": result.stderr.decode(errors="replace")}
        if transfer is not None and transfer.is_file():
            response["file"] = base64.b64encode(transfer.read_bytes()).decode()
        return response


try:
    HTTPServer(("127.0.0.1", int(os.environ["VOYAH_MOCK_PORT"])), Handler).serve_forever()
finally:
    fixture.tearDown()
