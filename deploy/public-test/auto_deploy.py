#!/usr/bin/python3

import subprocess


subprocess.run(["python3", "/srv/uvel-release/broker.py"], check=True)

exit_code = 0
for kind in ("backend", "pc", "h5lite"):
    result = subprocess.run(["python3", "/srv/uvel-release/promote.py", kind], check=False)
    if result.returncode:
        print(f"{kind}: promotion exited with status {result.returncode}", flush=True)
        exit_code = 1

raise SystemExit(exit_code)
