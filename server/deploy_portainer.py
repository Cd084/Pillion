"""Build the server image on the Docker host through Portainer and redeploy
the stack. No registry needed: the build context is uploaded directly.

    python deploy_portainer.py

Settings (environment variables):
  PORTAINER_URL       default https://192.168.129.204:9443
  PORTAINER_KEY_FILE  file whose first line is a Portainer API key
                      (default ~/.homedisplay/portainer.txt)
  PORTAINER_ENDPOINT  default 3
  PILLION_STACK       stack name, default pillion
"""
import io
import json
import os
import pathlib
import ssl
import sys
import tarfile
import urllib.request

HERE = pathlib.Path(__file__).parent
URL = os.environ.get("PORTAINER_URL", "https://192.168.129.204:9443").rstrip("/")
KEY = pathlib.Path(os.environ.get("PORTAINER_KEY_FILE", pathlib.Path.home() / ".homedisplay" / "portainer.txt")) \
    .read_text().splitlines()[0].strip()
ENDPOINT = os.environ.get("PORTAINER_ENDPOINT", "3")
STACK = os.environ.get("PILLION_STACK", "pillion")

CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE  # Portainer's self-signed certificate on the LAN


def call(method, path, body=None, content_type="application/json", raw=False, timeout=120):
    data = body if isinstance(body, (bytes, type(None))) else json.dumps(body).encode()
    req = urllib.request.Request(URL + path, data=data, method=method,
                                 headers={"X-API-Key": KEY, "Content-Type": content_type})
    with urllib.request.urlopen(req, context=CTX, timeout=timeout) as r:
        out = r.read()
    return out if raw else (json.loads(out) if out else None)


def context_tar() -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as t:
        for f in ("Dockerfile", "requirements.txt"):
            t.add(HERE / f, arcname=f)
        for p in (HERE / "pillion").rglob("*"):
            if p.is_file() and "__pycache__" not in p.parts:
                t.add(p, arcname=p.relative_to(HERE).as_posix())
    return buf.getvalue()


def main():
    print("building pillion:latest on the host…")
    # Host networking: the default bridge on that host has no DNS.
    out = call("POST", f"/api/endpoints/{ENDPOINT}/docker/build?t=pillion:latest&rm=1&networkmode=host",
               context_tar(), "application/x-tar", raw=True, timeout=900).decode(errors="replace")
    if '"error"' in out:
        sys.exit("build failed:\n" + out[-1500:])
    print("built")
    stack = next((s for s in call("GET", "/api/stacks") if s["Name"] == STACK), None)
    if not stack:
        sys.exit(f"no stack named {STACK}; create it from stack.yml first")
    content = call("GET", f"/api/stacks/{stack['Id']}/file")["StackFileContent"]
    call("PUT", f"/api/stacks/{stack['Id']}?endpointId={ENDPOINT}",
         {"stackFileContent": content, "env": stack.get("Env") or [], "prune": False, "pullImage": False})
    print(f"stack {STACK} redeployed")


if __name__ == "__main__":
    main()
