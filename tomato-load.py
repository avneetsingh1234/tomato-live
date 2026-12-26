"""Run from the folder containing Tomato's simulate.py with Java 21."""
import os, re, secrets, signal, sqlite3, subprocess, sys, tempfile, time
from pathlib import Path

jar = Path(sys.argv[1] if len(sys.argv)>1 else "/opt/tomato/app.jar").resolve(strict=True)
sim = Path("simulate.py").resolve(strict=True)

def interrupt(*_):
    raise KeyboardInterrupt

def audit(db):
    with sqlite3.connect(db.as_uri()+"?mode=ro", uri=True) as con:
        totals = con.execute("""SELECT count(*), sum(status='DELIVERED' AND paid=1
            AND rider_id IS NOT NULL) FROM orders""").fetchone()
        rows = con.execute("""SELECT order_id,
            sum(event='READY'),sum(event='RIDER_ASSIGNED'),sum(event='DELIVERED'),
            max(CASE WHEN event='RIDER_ASSIGNED' THEN occurred END) -
            max(CASE WHEN event='READY' THEN occurred END)
            FROM order_events GROUP BY order_id""").fetchall()
        print("Orders / paid and delivered:", *totals)
        if totals != (300,300) or len(rows)!=300 or any(
                row[1:4]!=(1,1,1) or row[4]<0 for row in rows):
            raise SystemExit("FAIL: check order counts or event history")
        times = sorted(row[4] for row in rows)
        print("READY to RIDER_ASSIGNED seconds (includes simulator wait)")
        print(f"p50 {times[149]:.3f}  p95 {times[284]:.3f}  max {times[-1]:.3f}")
        print("PASS: 300 orders, one assignment and delivery per order")

for sig in (signal.SIGHUP, signal.SIGTERM):
    signal.signal(sig, interrupt)
with tempfile.TemporaryDirectory(prefix="tomato-load-") as td:
    db = Path(td)/"load.db"
    log = Path(td)/"startup.log"
    common = dict(PATH=os.environ["PATH"], WEBHOOK_SECRET=secrets.token_hex(32))
    env = dict(common, DB=str(db), ENABLE_EVAL="true", JWT_SECRET=secrets.token_hex(32))
    print("Starting isolated JVM on loopback...")
    with log.open("w") as out:
        app = subprocess.Popen(["java","-Xms64m","-Xmx256m","-XX:ActiveProcessorCount=2",
            "-jar",str(jar),"--server.address=127.0.0.1","--server.port=0"],
            cwd=td,env=env,stdout=out,stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic()+80
            while True:
                data = log.read_text(errors="replace")
                match = re.search(r"Tomcat started on port (\d+)",data)
                if app.poll() is not None or time.monotonic()>deadline:
                    raise SystemExit("Startup failed\n"+data[-1200:])
                if match and "Started Tomato" in data and db.exists():
                    break
                time.sleep(.3)
            base = "http://127.0.0.1:"+match[1]
            print("Testing",base)
            subprocess.run([sys.executable,"-I",str(sim),"300"],cwd=td,
                           env=dict(common,BASE=base),check=True,timeout=180)
        finally:
            app.terminate()
            try:
                app.wait(timeout=12)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()
    audit(db)
