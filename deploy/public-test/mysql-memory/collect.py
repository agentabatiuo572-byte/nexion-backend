"""Take one host-side memory sample for the TEST MySQL container."""

import json
import logging
import re
import subprocess
from contextlib import closing
from datetime import datetime, timezone
from logging.handlers import RotatingFileHandler
from pathlib import Path


LOG = "/var/log/uvel-mysql-memory/samples.jsonl"
ARENA = 64 * 1024 * 1024
MAPPING = re.compile(rb"^([0-9a-f]+)-([0-9a-f]+) (\S+) \S+ \S+ (\d+)\s*(.*)")


def cgroup_memory(container_id):
    root = Path("/sys/fs/cgroup/system.slice") / f"docker-{container_id}.scope"
    limit = (root / "memory.max").read_text().strip()
    stats = dict(line.split() for line in (root / "memory.stat").read_text().splitlines())
    events = (line.split() for line in (root / "memory.events").read_text().splitlines())
    return {
        "current_bytes": int((root / "memory.current").read_text()),
        "peak_bytes": int((root / "memory.peak").read_text()),
        "max_bytes": None if limit == "max" else int(limit),
        **{f"{name}_bytes": int(stats[name]) for name in ("anon", "file", "inactive_file", "kernel")},
        "events": {key: int(count) for key, count in events},
    }


def process_memory(pid):
    rss = anon = largest_size = largest_anon = arena_count = arena_anon = 0
    pending = None
    with open(f"/proc/{pid}/smaps", "rb") as stream:
        for line in stream:
            if line.startswith(b"Rss:"):
                rss += int(line.split()[1]) * 1024
            elif line.startswith(b"Anonymous:"):
                resident = int(line.split()[1]) * 1024
                anon += resident
                size = end - start
                if mode == b"rw-p":
                    if size > largest_size:
                        largest_size, largest_anon = size, resident
                    # An aligned writable mapping may have an adjacent reserved tail.
                    if start % ARENA == 0 and size <= ARENA:
                        if size < ARENA:
                            pending = (end, start + ARENA, resident)
                            continue
                        arena_count += 1
                        arena_anon += resident
                elif mode == b"---p" and pending and pending[:2] == (start, end):
                    arena_count += 1
                    arena_anon += pending[2]
                pending = None
            elif match := MAPPING.match(line):
                start, end = int(match[1], 16), int(match[2], 16)
                mode = match[3] if match[4] == b"0" and not match[5] else None
    if not rss:
        raise ValueError("Empty smaps")
    return {
        "rss_bytes": rss,
        "anon_bytes": anon,
        "arena_64m_count": arena_count,
        "arena_64m_anon_bytes": arena_anon,
        "largest_rw_size_bytes": largest_size,
        "largest_rw_anon_bytes": largest_anon,
    }


def mysql_memory(container):
    address = next(n["IPAddress"] for n in container["NetworkSettings"]["Networks"].values()
                   if n["IPAddress"])
    password = next(v.split("=", 1)[1] for v in container["Config"]["Env"]
                    if v.startswith("MYSQL_ROOT_PASSWORD="))
    query = b"""
        SET SESSION transaction_read_only=1;
        SET SESSION max_execution_time=2500;
        SELECT SUM(CURRENT_NUMBER_OF_BYTES_USED),
               SUM(IF(EVENT_NAME LIKE 'memory/innodb/%', CURRENT_NUMBER_OF_BYTES_USED, NULL)),
               SUM(IF(EVENT_NAME LIKE 'memory/sql/%', CURRENT_NUMBER_OF_BYTES_USED, NULL)),
               SUM(IF(EVENT_NAME LIKE 'memory/temptable/%', CURRENT_NUMBER_OF_BYTES_USED, NULL)),
               SUM(IF(EVENT_NAME = 'memory/sql/THD::main_mem_root', SUM_NUMBER_OF_BYTES_ALLOC, NULL)),
               SUM(IF(EVENT_NAME = 'memory/sql/THD::main_mem_root', CURRENT_NUMBER_OF_BYTES_USED, NULL))
          FROM memory_summary_global_by_event_name;
        SELECT MAX(IF(VARIABLE_NAME = 'Connections', VARIABLE_VALUE, NULL)),
               MAX(IF(VARIABLE_NAME = 'Threads_connected', VARIABLE_VALUE, NULL)),
               MAX(IF(VARIABLE_NAME = 'Threads_running', VARIABLE_VALUE, NULL)),
               MAX(IF(VARIABLE_NAME = 'Uptime', VARIABLE_VALUE, NULL)),
               MAX(IF(VARIABLE_NAME = 'Innodb_buffer_pool_pages_data', VARIABLE_VALUE, NULL))
          FROM global_status
         WHERE VARIABLE_NAME IN ('Connections','Threads_connected','Threads_running',
                                 'Uptime','Innodb_buffer_pool_pages_data');
    """
    names = ("current_bytes", "innodb_bytes", "sql_bytes", "temptable_bytes",
             "thd_main_allocated_bytes", "thd_main_current_bytes", "connections",
             "threads_connected", "threads_running", "uptime_seconds", "buffer_pool_data_pages")
    values = subprocess.run(
        ["/usr/bin/mysql", "--no-defaults", "--protocol=TCP", "-h", address,
         "-uroot", "--connect-timeout=3", "-BN", "performance_schema"],
        env={"MYSQL_PWD": password}, input=query, stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL, check=True, timeout=8,
    ).stdout.split()
    if len(values) != len(names):
        raise ValueError("Missing MySQL metrics")
    return dict(zip(names, map(int, values)))


class SampleLog(RotatingFileHandler):
    def handleError(self, record):
        # The default handler prints tracebacks and suppresses write failures.
        raise


def main():
    sample = {"utc": datetime.now(timezone.utc).isoformat(timespec="seconds")}
    stage = "inspect"
    try:
        container = json.loads(subprocess.run(
            ["/usr/bin/docker", "inspect", "--type=container", "uvel-dev-mysql-1"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True, timeout=5,
        ).stdout)[0]
        state = container["State"]
        sample.update(container_id=container["Id"], pid=state["Pid"],
                      restart_count=container["RestartCount"], started_at=state["StartedAt"])
        stage = "cgroup"
        sample["cgroup"] = cgroup_memory(container["Id"])
        stage = "process"
        sample["process"] = process_memory(state["Pid"])
        stage = "mysql"
        sample["mysql"] = mysql_memory(container)
    except Exception as exc:
        # Retain completed stages. Never log command output, SQL or exception text.
        sample["error"] = {"stage": stage, "type": type(exc).__name__}
        if isinstance(exc, subprocess.CalledProcessError):
            sample["error"]["exit_code"] = exc.returncode

    # Four full backups hold seven days at 30 seconds per record up to 3 KiB each.
    try:
        with closing(SampleLog(LOG, maxBytes=16 * 1024 * 1024, backupCount=4, delay=True)) as log:
            log.emit(logging.makeLogRecord({"msg": json.dumps(sample, separators=(",", ":"))}))
    except Exception as exc:
        raise SystemExit(f"Cannot persist MySQL memory sample ({type(exc).__name__})") from None
    if "error" in sample:
        raise SystemExit(f"MySQL memory sampling failed at {stage} ({sample['error']['type']})")


if __name__ == "__main__":
    main()
