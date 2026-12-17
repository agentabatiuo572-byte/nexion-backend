"""Production backend handoff. Called only inside the existing locked broker transaction."""
import json
import os
from pathlib import Path
import re
import subprocess
import time
import zipfile
from datetime import datetime
from zoneinfo import ZoneInfo

BLUE = 'nexgrid-gray-backend.service'
PC = 'nexgrid-gray-pc.service'
GREEN = 'nexgrid-bg-api.service'
GREEN_PC = 'nexgrid-bg-pc.service'
UNITS = Path('/run/systemd/system')
SWITCH = Path('/run/nexgrid-bg-active.map')
CURRENT = Path('/srv/nexgrid/current')
GUARD = 'BOOT-INF/classes/ffdd/opsconsole/shared/config/TestHttpOnlyDeployment.class'
START = 'UVEL_BACKEND_READY role='
START_HEADROOM_GIB = 28
HANDOFF_HEADROOM_GIB = 20


def log(message):
    print('PROD BLUE/GREEN', message, flush=True)


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def run(*args, timeout=60):
    result = subprocess.run(args, text=True, capture_output=True, timeout=timeout)
    require(result.returncode == 0, 'BLUE_GREEN_COMMAND_FAILED:' + args[0] + ':' + args[1])
    return result.stdout.strip()


def write(path, contents):
    temporary = path.with_name(path.name + '.next')
    with temporary.open('w') as stream:
        os.fchmod(stream.fileno(), 0o600)
        stream.write(contents)
    os.replace(temporary, path)


def prop(unit, field):
    return run('systemctl', 'show', '--no-pager', unit, '-p', field, '--value')


def pid(unit):
    return prop(unit, 'MainPID')


def process(unit, release):
    n = pid(unit)
    proc = Path('/proc', n)
    if n == '0' or (proc / 'cwd').resolve() != Path(release):
        return False
    if unit in (BLUE, GREEN):
        return any(p.resolve() == Path(release) / 'backend.jar' for p in (proc / 'fd').glob('*'))
    return True


def service_environment(unit):
    data = Path('/proc', pid(unit), 'environ').read_bytes().decode().split('\0')
    return dict(item.split('=', 1) for item in data if '=' in item)


def window():
    for zone in ('Asia/Ho_Chi_Minh', 'Asia/Shanghai'):
        now = datetime.now(ZoneInfo(zone))
        require(10 <= now.hour * 60 + now.minute < 1430, 'OUTSIDE_SETTLEMENT_WINDOW_REQUIRED')


def workers(retiring=False):
    master = prop('nginx', 'MainPID')
    return {line.split()[0] for line in run('ps', '--ppid', master, '-o', 'pid=,args=').splitlines()
            if 'nginx: worker process' in line and ('shutting down' in line) == retiring}


def route(green):
    old = workers()
    if green:
        write(SWITCH, '~^ 1;' + '\n')
    else:
        SWITCH.unlink(missing_ok=True)
    conf = run('nginx', '-T')
    for name, port, count in [('api', 8110, 30), ('pc', 3002, 12)]:
        require(conf.count('proxy_pass http://$nexgrid_bg_' + name + ';') >= count
                and f'proxy_pass http://127.0.0.1:{port};' not in conf, 'INCOMPLETE_NGINX_HANDOFF')
    require(('/run/nexgrid-bg-active.map:' in conf) == green, 'NGINX_ROUTE_MISMATCH')
    run('systemctl', 'reload', 'nginx')
    for _ in range(50):
        time.sleep(0.2)
        new = workers()
        if new and old.isdisjoint(new):
            log('new traffic -> ' + ('8111/3003' if green else '8110/3002'))
            return old
    raise RuntimeError('NGINX_RELOAD_NOT_CONFIRMED')


def streams_only(api, pc, generation):
    # /ws/ alone enables upstream TCP keepalive. All other nginx upstream
    # connections and every in-flight PC request must disappear. Never infer
    # WebSockets from age, bytes sent or an empty TCP queue.
    retiring = workers(retiring=True)
    if generation is not None:
        # On rollback the original blue workers may still own requests on 8110.
        # Only the green generation has to retire before we can release 8111.
        retiring &= generation
    incoming = {}
    ws = {}
    node = pid(PC if api == 8110 else GREEN_PC)
    for row in run('ss', '-Htnpo', 'state', 'established').splitlines():
        fields = row.split()
        local = fields[2].rsplit(':', 1)[1]
        remote = fields[3].rsplit(':', 1)[1]
        match = re.search(r'\bpid=(\d+),', row)
        owner = match[1] if match else None
        if local == str(pc) or remote == str(pc):
            return False
        if local in ('80', '443') and owner in retiring:
            incoming[owner] = incoming.get(owner, 0) + 1
        if remote != str(api):
            continue
        if owner == node and node != '0':
            # Undici keeps connections even when no clients are connected to this PC.
            if fields[:2] != ['0', '0']:
                return False
            continue
        if owner not in retiring or 'timer:(keepalive,' not in row or fields[:2] != ['0', '0']:
            return False
        ws[owner] = ws.get(owner, 0) + 1
    # Each remaining upgraded connection owns an exclusive HTTP/1.1 client.
    # Any extra client could be a slow buffered upload: wait for it.
    return incoming == ws and set(incoming) == retiring


def drain(api, pc, generation=None):
    consecutive = 0
    for _ in range(180):
        time.sleep(1)
        consecutive = consecutive + 1 if streams_only(api, pc, generation) else 0
        if consecutive >= 5:
            log(f'{api} requests drained; realtime connections may reconnect')
            return
    raise RuntimeError('REQUESTS_STILL_DRAINING')


def api_checks(b, port):
    url = 'http://127.0.0.1:' + str(port)
    require(json.loads(b.fetch(url + '/actuator/health', 401)).get('code') == 401,
            'BACKEND_SECURITY_BOUNDARY_FAILED')
    data = json.loads(b.fetch(url + '/api/config/platform', headers={
        'X-Nexion-Edge-Country': 'JP', 'CF-IPCountry': 'JP'}))
    require(data.get('code') == 0, 'BACKEND_CONFIG_FAILED')
    b.fetch(url + '/api/admin/auth/session', 401)


def ready(unit, release, marker=None):
    invocation = prop(unit, 'InvocationID')
    for _ in range(90):
        require(invocation and prop(unit, 'ActiveState') == 'active'
                and invocation == prop(unit, 'InvocationID'), 'SERVICE_CHANGED:' + unit)
        if process(unit, release):
            if not marker or marker in run('journalctl', '--no-pager', '-o', 'cat',
                                          '_SYSTEMD_INVOCATION_ID=' + invocation, '-n', '500'):
                return invocation
        time.sleep(1)
    raise RuntimeError('ROLE_OR_PROCESS_NOT_READY:' + unit)


def green_ok(b, target, pc):
    require(process(GREEN, target) and process(GREEN_PC, pc), 'GREEN_PROCESS_CHANGED')
    require(service_environment(GREEN_PC).get('NEXION_BACKEND_URL') == 'http://127.0.0.1:8111',
            'GREEN_PC_WRONG_API')
    api_checks(b, 8111)
    html = b.fetch('http://127.0.0.1:3003/')
    require(b'<html' in html.lower() and b'/_next/' in html, 'GREEN_PC_DOCUMENT_FAILED')
    # Exercise the actual BFF -> green authentication rejection, not its local missing-cookie check.
    denied = json.loads(b.fetch('http://127.0.0.1:3003/api/admin/auth/session', 401,
                                headers={'Cookie': 'nexion_admin_token=invalid-health-check'}))
    require(denied.get('code') == 401 and denied.get('message') != 'ADMIN_SESSION_MISSING',
            'PC_BACKEND_AUTH_CHECK_FAILED')


def check_memory(minimum_gib, seconds=0):
    # MemAvailable is in KiB. Include both ends of the observation window.
    samples = []
    for second in range(seconds + 1):
        if second:
            time.sleep(1)
        available = int(re.search(r'^MemAvailable:\s+(\d+)', Path('/proc/meminfo').read_text(), re.M)[1])
        samples.append(available)
        require(available >= minimum_gib * 1024**2, 'INSUFFICIENT_PROD_MEMORY_HEADROOM')
    # Linux PSI full measures time when all non-idle tasks stalled on memory.
    pressure = Path('/proc/pressure/memory').read_text()
    full = float(re.search(r'^full\s+.*?\bavg60=([0-9.]+)', pressure, re.M)[1])
    log(f'memory minimum={min(samples) / 1024**2:.2f} GiB over {seconds}s, '
        f'required={minimum_gib} GiB, full avg60={full:.2f}%')
    require(full == 0, 'PROD_MEMORY_PRESSURE')


def warm(b, target, manifest, pc):
    with zipfile.ZipFile(target / 'backend.jar') as jar:
        require(GUARD in jar.namelist() and b'nexion.deployment.prod-http-only' in jar.read(GUARD),
                'UNSUPPORTED_PROD_HTTP_ONLY_JAR')
    for port in (8111, 3003):
        require(not run('ss', '-Hlnt', 'sport', '=', ':' + str(port)), 'TEMPORARY_PORT_IN_USE')
    for unit in (GREEN, GREEN_PC):
        require(not (UNITS / unit).exists() and pid(unit) == '0', 'TEMPORARY_UNIT_BUSY')
    require(service_environment(PC).get('NEXION_BACKEND_URL') == 'http://127.0.0.1:8110',
            'UNEXPECTED_PC_BACKEND')
    # Use the effective production unit and every existing hardening and environment
    # directive. The original pre-start guard still checks the live previous jar.
    source = run('systemctl', '--no-pager', 'cat', BLUE)
    start = [s for s in source.splitlines() if s.startswith('ExecStart=/')][-1]
    guard = [s for s in source.splitlines() if s.startswith('ExecStartPre=/')][-1]
    checks = re.findall(r'--status (/etc/nexgrid-backend-[\w.-]+\.sha256)', guard)
    approved = manifest['sha256'] + '  /srv/nexgrid/current/backend/backend.jar'
    require(any(enrolled(b, Path(f), approved) for f in checks), 'STARTUP_DIGEST_NOT_ENROLLED')
    require(' -jar /srv/nexgrid/current/backend/backend.jar' in start
            and '--server.port=' not in start, 'UNEXPECTED_PROD_START')
    # In addition, require the identical operator-approved digest for the immutable
    # candidate path, under the same service account, before this JVM can start.
    check = 'ExecStartPre=/bin/sh -c \'echo "' + manifest['sha256'] + '  ' + str(target)
    check += '/backend.jar" | /usr/bin/sha256sum --strict --check --status\''
    command = start.replace('/srv/nexgrid/current/backend/', str(target) + '/')
    # PROD allows 200 connections. Keep 128 for the primary and leave 24 for other clients.
    require('--spring.datasource.hikari.maximum-pool-size=128' in command, 'REVIEW_POOL_BUDGET')
    command = command.replace('--spring.datasource.hikari.maximum-pool-size=128',
                              '--spring.datasource.hikari.maximum-pool-size=48')
    command += (' --nexion.deployment.prod-http-only=true --server.port=8111'
                ' --server.shutdown=graceful --logging.file.name=/srv/nexgrid/logs/green.log')
    write(UNITS / GREEN, source + '\n[Service]\nWorkingDirectory=' + str(target) +
          '\nRuntimeDirectory=\nRuntimeDirectory=nexgrid-prod-green\n' + check + '\nExecStart=\n' + command +
          '\nSuccessExitStatus=143\n')
    ui = run('systemctl', '--no-pager', 'cat', PC)
    require('PORT=3002' in ui and 'NEXION_BACKEND_URL=http://127.0.0.1:8110' in ui
            and 'HOSTNAME=127.0.0.1' in ui, 'UNEXPECTED_PC_UNIT')
    ui = ui.replace('/srv/nexgrid/current/pc', str(pc))
    write(UNITS / GREEN_PC, ui + '\n[Service]\nEnvironment=PORT=3003 NEXION_BACKEND_URL=http://127.0.0.1:8111\n')
    run('systemctl', 'daemon-reload')
    require('--nexion.deployment.prod-http-only=true' in prop(GREEN, 'ExecStart')
            and str(target) + '/backend.jar' in prop(GREEN, 'ExecStartPre')
            and prop(GREEN, 'EnvironmentFiles') == prop(BLUE, 'EnvironmentFiles')
            and prop(GREEN, 'User') == prop(BLUE, 'User') == 'nexgrid'
            and prop(GREEN_PC, 'User') == prop(PC, 'User') == 'nexgrid', 'UNIT_POLICY_DRIFT')
    check_memory(START_HEADROOM_GIB)
    run('systemctl', 'start', GREEN)
    ready(GREEN, target, START + 'PROD_HTTP_ONLY port=8111')
    api_checks(b, 8111)
    run('systemctl', 'start', GREEN_PC)
    ready(GREEN_PC, pc)
    for attempt in range(15):
        try:
            green_ok(b, target, pc)
            log('candidate HTTP-only and existing PC build verified')
            return
        except (OSError, RuntimeError):
            if attempt == 14:
                raise
            time.sleep(1)


def enrolled(b, path, expected):
    b.trusted(path)
    return path.read_text().strip() == expected


def retire():
    for unit in (GREEN_PC, GREEN):
        if (UNITS / unit).exists():
            run('systemctl', 'stop', unit)
            require(pid(unit) == '0', 'TEMPORARY_UNIT_STILL_RUNNING')
            (UNITS / unit).unlink()
    run('systemctl', 'daemon-reload')
    log('temporary pair retired')


def stop_blue(b):
    invocation = prop(BLUE, 'InvocationID')
    b.service('backend', 'stop')
    require(pid(BLUE) == '0' and not run('ss', '-Hlnt', 'sport', '=', ':8110'), 'PRIMARY_STILL_RUNNING')
    result = prop(BLUE, 'Result')
    if result == 'exit-code' and prop(BLUE, 'ExecMainStatus') == '143':
        journal = run('journalctl', '--no-pager', '-o', 'cat', '-n', '100',
                      '_SYSTEMD_INVOCATION_ID=' + invocation)
        require('Shutdown completed.' in journal and 'HikariPool' in journal, 'UNCLEAN_JVM_EXIT')
    else:
        require(result == 'success', 'ABNORMAL_PRIMARY_STOP')
    log('previous JVM exited; listener free')


def cutover(b, tx, manifest):
    previous = Path(tx['previous'])
    target = Path(tx['candidate'])
    pc = Path(b.current('pc'))
    require(target.parent == b.RELEASES / 'backend' and re.fullmatch(r'\d+-[a-f0-9]{12}', target.name)
            and target == target.resolve(), 'BAD_BACKEND_PATH')
    require(pc.parent == b.RELEASES / 'pc' and re.fullmatch(r'\d+-[a-f0-9]{12}', pc.name), 'BAD_PC_PATH')
    window()
    require(not SWITCH.exists() and not any((UNITS / u).exists() for u in (GREEN, GREEN_PC)),
            'UNRESOLVED_OLD_HANDOFF')
    check_memory(START_HEADROOM_GIB, seconds=60)
    window()
    require(not workers(retiring=True), 'EARLIER_NGINX_CONNECTIONS_STILL_DRAINING')
    b.health('backend', str(previous))
    b.health('pc', str(pc))
    tx['bg'] = 'warming'
    b.save(b.STATE / 'transaction.json', tx)
    warm(b, target, manifest, pc)
    require(b.schema_hash() == tx['schema_before'], 'WARMUP_CHANGED_SCHEMA')
    check_memory(HANDOFF_HEADROOM_GIB)
    window()
    tx['bg'] = 'switching'
    b.save(b.STATE / 'transaction.json', tx)
    route(True)
    drain(8110, 3002)
    window()
    green_ok(b, target, pc)
    b.require_backend_schema_boundary(target, tx)
    require(b.schema_hash() == tx['schema_before'], 'SCHEMA_CHANGED_BEFORE_HANDOFF')
    ref = b.command('git', 'ls-remote', '--heads',
                    'https://github.com/agentabatiuo572-byte/nexion-backend.git', 'refs/heads/main', timeout=30)
    require(ref.split()[0] == manifest['sha'], 'STALE_SCM_BUILD')
    require(process(BLUE, previous), 'OLD_PRIMARY_CHANGED')
    window()
    green_ok(b, target, pc)
    check_memory(HANDOFF_HEADROOM_GIB)
    tx['bg'] = 'promoting'
    b.save(b.STATE / 'transaction.json', tx)
    stop_blue(b)
    b.link('backend', target)
    b.service('backend', 'start')
    ready(BLUE, target, START + 'PRIMARY port=8110')
    b.health('backend', str(target), attempts=60)
    b.health('pc', str(pc))
    tx['bg'] = 'returning'
    b.save(b.STATE / 'transaction.json', tx)
    route(False)
    b.health('backend', str(target))
    tx['bg'] = 'serving'
    b.save(b.STATE / 'transaction.json', tx)


def finish(b, tx):
    if tx.get('bg') == 'serving':
        b.health('backend', tx['candidate'])
        if (UNITS / GREEN).exists() or (UNITS / GREEN_PC).exists():
            drain(8111, 3003)
            retire()


def restore(b, tx):
    old = Path(tx['previous'])
    target = Path(tx['candidate'])
    if tx['bg'] == 'preflight':
        require(process(BLUE, old), 'PREFLIGHT_PRIMARY_MISMATCH')
        b.health('backend', str(old), attempts=3)
        return
    if tx['bg'] == 'warming':
        # No route or release link has moved. A failed fingerprint read must
        # block deployment without stopping the primary that is still serving.
        retire()
        require(process(BLUE, old) and b.current('backend') == str(old), 'WARMUP_PRIMARY_MISMATCH')
        b.require_backend_schema_boundary(old, tx)
        if (b.STATE / 'HALTED.json').exists() or b.schema_hash() != tx['schema_before']:
            b.service('backend', 'stop')
            raise RuntimeError('SCHEMA_CHANGED_CODE_ROLLBACK_HELD')
        b.health('backend', str(old), attempts=3)
        return
    try:
        b.require_backend_schema_boundary(old, tx)
        require(not (b.STATE / 'HALTED.json').exists() and b.schema_hash() == tx['schema_before'],
                'SCHEMA_CHANGED_CODE_ROLLBACK_HELD')
    except Exception:
        b.service('backend', 'stop')
        retire()
        raise
    if not process(BLUE, old):
        if process(BLUE, target) and not SWITCH.exists() and process(GREEN, target):
            green_ok(b, target, Path(b.current('pc')))
            route(True)
            drain(8110, 3002)
        b.service('backend', 'stop')
        require(pid(BLUE) == '0', 'PRIMARY_STILL_RUNNING')
        b.link('backend', old)
        b.service('backend', 'start')
    elif b.current('backend') != str(old):
        b.link('backend', old)
    b.health('backend', str(old), attempts=45)
    require(process(BLUE, old), 'RESTORED_PROCESS_MISMATCH')
    retiring_green = route(False)
    drain(8111, 3003, retiring_green)
    retire()
    log('previous release restored and verified')
