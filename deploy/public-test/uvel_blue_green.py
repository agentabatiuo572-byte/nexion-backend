"""UVEL TEST only. Imported by the root promoter after the existing source and DB gates."""
import fcntl
from datetime import datetime
import json
import os
from pathlib import Path
import re
import subprocess as sp
import time
import urllib.error
import urllib.request
import zipfile
from zoneinfo import ZoneInfo

BASE = Path('/srv/uvel-release')
APP = Path('/srv/uvel-app')
CURRENT = APP / 'current/backend'
PREVIOUS = APP / 'previous/backend'
PENDING = BASE / 'backend-switch.json'
ROUTE = Path('/run/uvel-test-green.active.map')
BLUE = 'uvel-api.service'
GREEN = 'uvel-api-green.service'
UNIT = Path('/etc/systemd/system') / BLUE
TEMP_UNIT = Path('/run/systemd/system') / GREEN
ROLE = 'BOOT-INF/classes/ffdd/opsconsole/shared/config/TestHttpOnlyDeployment.class'
# Cover the current 120s upstream timeout and let persistent connections close naturally.
DRAIN_SECONDS = 180


def log(message):
    print('backend blue-green: ' + message, flush=True)


def run(*args):
    return sp.check_output(args, text=True, timeout=115).strip()


def atomic(path, value, mode=0o600):
    tmp = path.with_name(path.name + '.next')
    tmp.write_text(value)
    tmp.chmod(mode)
    os.replace(tmp, path)


def prop(unit, name):
    return run('systemctl', 'show', unit, '-p', name, '--value')


def workers(shutting_down=False):
    master = prop('nginx', 'MainPID')
    return {line.split()[0] for line in run('ps', '--ppid', master, '-o', 'pid=,args=').splitlines()
            if 'nginx: worker process' in line and ('shutting down' in line) == shutting_down}


def route(green):
    old = workers()
    if green:
        atomic(ROUTE, '~^ 127.0.0.1:8111;' + '\n')
    else:
        ROUTE.unlink(missing_ok=True)
    config = run('nginx', '-T')
    if config.count('proxy_pass http://$uvel_test_backend;') < 10 or (
            green != ('~^ 127.0.0.1:8111;' in config)):
        raise RuntimeError('UNEXPECTED_TEST_ROUTE')
    run('systemctl', 'reload', 'nginx')
    for _ in range(50):
        time.sleep(0.2)
        current = workers()
        if current and current.isdisjoint(old):
            log('traffic -> ' + ('8111' if green else '8110'))
            return
    raise RuntimeError('NGINX_WORKERS_DID_NOT_SWITCH')


def drained(port, seconds):
    # Old nginx workers can still be streaming a download, POST or a WebSocket.
    idle = 0
    for _ in range(seconds * 4):
        time.sleep(0.25)
        connections = run('ss', '-Htn', 'state', 'established', 'sport', '=', ':' + str(port))
        idle = 0 if connections else idle + 1
        # A worker may still be buffering a POST with no upstream connection yet.
        if idle >= 6 and not workers(shutting_down=True):
            return True
    return False


def health(port):
    request = urllib.request.Request(f'http://127.0.0.1:{port}/api/config/platform',
                                     headers={'X-Nexion-Edge-Country': 'JP'})
    try:
        with urllib.request.urlopen(request, timeout=3) as response:
            body = json.load(response)
            return response.status == 200 and isinstance(body, dict) and body.get('code') in (0, 200)
    except (OSError, ValueError, urllib.error.URLError) as error:
        log(f'{port} health pending ({type(error).__name__})')
        return False


def running(unit, version):
    process = prop(unit, 'MainPID')
    return any(fd.resolve() == version / 'backend.jar' for fd in Path('/proc', process, 'fd').glob('*'))


def ready(unit, port, version, role=None):
    marker = f'UVEL_BACKEND_READY role={role} port={port}'
    invocation = prop(unit, 'InvocationID')
    for _ in range(60):
        if not invocation or invocation != prop(unit, 'InvocationID') or prop(unit, 'ActiveState') != 'active':
            raise RuntimeError(f'{port}_PROCESS_CHANGED')
        if role:
            result = sp.run(['journalctl', '--no-pager', '-o', 'cat', '-g', marker,
                             '_SYSTEMD_INVOCATION_ID=' + invocation, '-n', '1'],
                            text=True, stdout=sp.PIPE, timeout=10)
            if result.returncode not in (0, 1):
                result.check_returncode()
            if marker not in result.stdout:
                time.sleep(2)
                continue
        if health(port) and running(unit, version) and invocation == prop(unit, 'InvocationID'):
            log(f'{port} healthy pid=' + prop(unit, 'MainPID'))
            return invocation
        time.sleep(2)
    raise RuntimeError(f'{port}_HEALTH_FAILED')


def start_green(target):
    # Never run a legacy jar that would silently ignore the HTTP-only flag.
    with zipfile.ZipFile(target / 'backend.jar') as jar:
        if ROLE not in jar.namelist():
            raise RuntimeError('NO_HTTP_ONLY_SUPPORT')
    if int(re.search(r'MemAvailable:\s+(\d+)', Path('/proc/meminfo').read_text())[1]) < 6 * 1024**2:
        raise RuntimeError('LESS_THAN_ONE_SERVICE_MEMORY_LIMIT_FREE')
    if run('ss', '-Hlnt', 'sport', '=', ':8111'):
        raise RuntimeError('GREEN_PORT_IN_USE')
    # Always inherit the TEST user, hardening, payment policy, secrets and service drop-ins.
    unit = UNIT.read_text()
    start = next(line for line in unit.splitlines() if line.startswith('ExecStart='))
    if ('--server.address=127.0.0.1' not in start or '--spring.profiles.active=dev' not in start
            or start.count(str(CURRENT) + '/') != 2 or '--server.port=' in start):
        raise RuntimeError('UNEXPECTED_TEST_UNIT')
    command = start.replace(str(CURRENT) + '/', str(target) + '/')
    command += (' --server.port=8111 --nexion.deployment.test-http-only=true'
                ' --server.shutdown=graceful --logging.file.name=/var/log/uvel-api/green.log')
    unit = unit.replace(start, command).replace('/run/uvel-api', '/run/uvel-api-green')
    unit = unit.replace('RuntimeDirectory=uvel-api\n', 'RuntimeDirectory=uvel-api-green\n')
    # A deliberate stop retires the temporary unit without leaving a failed service.
    # An unsolicited JVM termination must still cause an automatic restart.
    unit += '\n[Service]\nSuccessExitStatus=143\nRestartForceExitStatus=143\n'
    atomic(TEMP_UNIT, unit, 0o644)
    dropins = Path(str(TEMP_UNIT) + '.d')
    if not dropins.is_symlink():
        dropins.symlink_to(str(UNIT) + '.d')
    if dropins.resolve() != Path(str(UNIT) + '.d'):
        raise RuntimeError('UNEXPECTED_GREEN_DROPINS')
    run('systemctl', 'daemon-reload')
    effective = prop(GREEN, 'ExecStart')
    if not all(value in effective for value in (str(target) + '/backend.jar', '--server.port=8111',
                                                 '--nexion.deployment.test-http-only=true')):
        raise RuntimeError('GREEN_UNIT_OVERRIDE')
    run('systemctl', 'start', GREEN)
    return ready(GREEN, 8111, target, 'TEST_HTTP_ONLY')


def retire_green():
    if not TEMP_UNIT.exists():
        return
    if prop(GREEN, 'MainPID') != '0':
        if not drained(8111, 20):
            log('green draining long connections; retry on next timer')
            return
    run('systemctl', 'stop', GREEN)
    TEMP_UNIT.unlink()
    Path(str(TEMP_UNIT) + '.d').unlink(missing_ok=True)
    run('systemctl', 'daemon-reload')
    log('green retired')


def release(path):
    if path.parent != APP / 'releases/backend' or not re.fullmatch('[0-9a-f]{12}-b[0-9]+', path.name):
        raise RuntimeError('INVALID_RELEASE_PATH')
    return path


def restore(state, link, reason):
    old = release(Path(state['old']))
    target = release(Path(state['target']))
    failure = dict(reason=reason, time=int(time.time()), previous=str(old), previous_healthy=False)
    try:
        if CURRENT.resolve() not in (old, target):
            raise RuntimeError('UNEXPECTED_CURRENT_VERSION')
        if not running(BLUE, old):
            if running(BLUE, target) and not ROUTE.exists() and running(GREEN, target) and health(8111):
                route(True)
                if not drained(8110, DRAIN_SECONDS):
                    raise RuntimeError('ROLLBACK_PRIMARY_BUSY')
            link(CURRENT, old)
            run('systemctl', 'restart', BLUE)
        elif CURRENT.resolve() != old:
            link(CURRENT, old)
        ready(BLUE, 8110, old)  # Pre-upgrade releases have no role marker.
        if state['switching']:
            route(False)
        link(PREVIOUS, Path(state['previous']))
        failure['previous_healthy'] = True
        atomic(target / 'failed.json', json.dumps(failure))
        PENDING.unlink()
        retire_green()
        log('PREVIOUS_STATE_RESTORED ' + old.name)
    except Exception:
        atomic(BASE / 'backend-recovery-failed.json', json.dumps(failure))
        raise


def begin(link):
    lock = (BASE / 'backend-switch.lock').open('a')
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    if PENDING.exists():
        # A killed deploy process must not turn an unconfirmed link into ALREADY_DEPLOYED.
        restore(json.loads(PENDING.read_text()), link, 'INTERRUPTED_SWITCH')
    if ROUTE.exists():
        raise RuntimeError('UNEXPECTED_GREEN_ROUTE')
    retire_green()
    return lock


def promote(old, target, link, confirm_source):
    if not old or TEMP_UNIT.exists():
        raise RuntimeError('PRIMARY_REQUIRED_OR_DRAINING')
    # TEST daily close and Monday F4 settlement are both at Vietnam midnight.
    now = datetime.now(ZoneInfo('Asia/Ho_Chi_Minh'))
    if not 5 <= now.hour * 60 + now.minute < 1435:
        log('defer handoff during TEST settlement window')
        return
    state = dict(old=str(release(old)), target=str(release(target)),
                 previous=str(release(PREVIOUS.resolve())), switching=False)
    ready(BLUE, 8110, old)
    atomic(PENDING, json.dumps(state))
    try:
        log('warming ' + target.name)
        green_id = start_green(target)
        confirm_source()
        state['switching'] = True
        atomic(PENDING, json.dumps(state))
        route(True)
        if not drained(8110, DRAIN_SECONDS):
            raise RuntimeError('PRIMARY_BUSY')
        confirm_source()
        if ready(GREEN, 8111, target, 'TEST_HTTP_ONLY') != green_id:
            raise RuntimeError('GREEN_RESTARTED')
        log('stopping old primary')
        invocation = prop(BLUE, 'InvocationID')
        run('systemctl', 'stop', BLUE)
        if prop(BLUE, 'MainPID') != '0' or run('ss', '-Hlnt', 'sport', '=', ':8110'):
            raise RuntimeError('PRIMARY_STILL_RUNNING')
        # The TEST JVM exits 128 + SIGTERM on an explicit systemctl stop. Confirm that
        # this very process completed its shutdown hook. Leave Restart=on-failure intact.
        result = prop(BLUE, 'Result')
        if result == 'exit-code' and prop(BLUE, 'ExecMainStatus') == '143':
            marker = 'HikariPool-1 - Shutdown completed.'
            journal = run('journalctl', '--no-pager', '-o', 'cat', '-n', '50',
                          '_SYSTEMD_INVOCATION_ID=' + invocation)
            if marker not in journal:
                raise RuntimeError('PRIMARY_SHUTDOWN_INCOMPLETE')
            log('confirmed JVM termination after database pool shutdown')
        elif result != 'success':
            raise RuntimeError('PRIMARY_NOT_CLEANLY_STOPPED')
        link(CURRENT, target)
        run('systemctl', 'start', BLUE)
        ready(BLUE, 8110, target, 'PRIMARY')
        run('systemctl', 'enable', BLUE)
        link(PREVIOUS, old)
        receipt = json.loads((target / 'receipt.json').read_text())
        receipt.update(deployed_at=int(time.time()), previous=str(old))
        route(False)
        atomic(target / 'deployment.json', json.dumps(receipt, indent=2), 0o644)
        PENDING.unlink()
    except Exception as error:
        restore(state, link, str(error))
        raise
    retire_green()
    log('DEPLOYED ' + target.name)
