"""Start a loopback-only evaluation server with fresh data and ephemeral keys."""
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import urlopen

root = Path(__file__).resolve().parent
os.chdir(root)
port = int(os.getenv("PORT", "8080"))
base = f"http://127.0.0.1:{port}"
db = f"local-{secrets.token_hex(8)}.db"
env = dict(os.environ, JWT_SECRET=secrets.token_hex(32),
           WEBHOOK_SECRET=secrets.token_hex(32), ENABLE_EVAL="true",
           DB=db, PORT=str(port), SERVER_ADDRESS="127.0.0.1", BASE=base)
with subprocess.Popen(["java", "-jar", "target/tomato-1.0.jar"], env=env) as server:
    try:
        for _ in range(120):
            if server.poll() is not None:
                raise RuntimeError("Spring Boot exited during startup")
            try:
                if Path(db).exists():
                    with urlopen(base + "/docs", timeout=5) as page:
                        assert b"Swagger UI" in page.read()
                        print(page.status, page.url)
                    break
            except URLError:
                pass
            time.sleep(0.5)
        else:
            raise TimeoutError("Swagger did not start")
        with urlopen(base + "/v3/api-docs", timeout=10) as response:
            print("API paths", list(json.load(response)["paths"]))
        print("Database", db, "Java PID", server.pid, flush=True)
        if sys.argv[1:]:
            client = dict(env)
            del client["JWT_SECRET"]
            client.pop("SUPPORT_AI_KEY", None)
            subprocess.run([sys.executable, "simulate.py", *sys.argv[1:]],
                           env=client, check=True)
        if "--test" not in sys.argv:
            server.wait()
    finally:
        if server.poll() is None:
            server.terminate()
