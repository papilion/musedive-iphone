#!/usr/bin/env python3
"""Fast ctl for MuseDive Linux: talks to the resident unix socket directly,
skipping the .NET CLI process-start cost (~140 ms).
Usage: musedive-ctl.py status|capture|screenshot|click X Y|toggle|arm|disarm
"""
import os
import socket
import sys


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    runtime = os.environ.get("XDG_RUNTIME_DIR", "/tmp")
    path = os.path.join(runtime, "musedive-linux.sock")
    cmd = " ".join(sys.argv[1:])
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
        s.settimeout(10)
        s.connect(path)
        s.sendall((cmd + "\n").encode())
        data = b""
        while not data.endswith(b"\n"):
            chunk = s.recv(65536)
            if not chunk:
                break
            data += chunk
    sys.stdout.write(data.decode(errors="replace"))
    return 1 if b'"error"' in data else 0


if __name__ == "__main__":
    raise SystemExit(main())
