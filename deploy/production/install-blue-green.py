"""One-time PROD integration. Run from a reviewed root-owned directory, never from the web app."""
from pathlib import Path
import fcntl
import hashlib
import json
import os
import shutil
import subprocess

CD = Path('/srv/nexgrid/cd')
BACKUP = CD / 'bug1041-before-blue-green'
BROKER = Path('/usr/local/lib/nexgrid-prod-release/release_broker.py')
MODULE = BROKER.with_name('nexgrid_blue_green.py')
ROUTES = Path('/etc/nginx/conf.d/00-nexgrid-bg.conf')
GRACE = Path('/etc/systemd/system/nexgrid-gray-backend.service.d/99-prod-graceful.conf')
SITES = {
    Path('/etc/nginx/sites-available/nexgrid-domains'): '34e3116cf4241ef68874fbb40a3b91737977cbc46af1ad941a7ee0390dd42b68',
    Path('/etc/nginx/sites-available/nexgrid-gray'): '20aff2582399902ef599cb7128e5c68628928321956a0391fa7a9900a3f20b91',
    Path('/etc/nginx/sites-enabled/zz-faker.thinksome.win-https.conf'): '2b31e68501963dbf427d4f48749d2b2e4a2f0f67aa66f567b570f6c4370894f1',
}
MAP = """map $host $nexgrid_bg_switch {
    default 0;
    include /run/nexgrid-bg-*.map;
}
map $nexgrid_bg_switch $nexgrid_bg_api {
    default 127.0.0.1:8110;
    1 127.0.0.1:8111;
}
map $nexgrid_bg_switch $nexgrid_bg_pc {
    default 127.0.0.1:3002;
    1 127.0.0.1:3003;
}
"""


def require(ok, error):
    if not ok:
        raise RuntimeError(error)


def run(*args):
    subprocess.run(args, check=True, timeout=45)


def write(path, content, mode):
    tmp = path.with_name(path.name + '.next')
    with tmp.open('x') as stream:
        os.fchmod(stream.fileno(), mode)
        stream.write(content)
    os.replace(tmp, path)


def patch(source):
    # Only change the backend handoff in an approved, already-staged deployment.
    initial = "    save(STATE/'transaction.json',transaction)\n    try:\n        service(component,'stop')"
    require(source.count(initial) == 1, 'UNRECOGNISED_TRANSACTION_START')
    source = source.replace(initial, """    if component=='backend' and previous and not probe:
        transaction['bg']='preflight'
""" + initial)
    source = source.replace('def restore(transaction):\n', """def restore(transaction):
    if transaction.get('bg') and transaction['component']=='backend':
        trusted(Path(__file__).with_name('nexgrid_blue_green.py'))
        import nexgrid_blue_green
        return nexgrid_blue_green.restore(sys.modules[__name__],transaction)
""")
    block = """        service(component,'stop')
        link(component,release)
        service(component,'start')
        health(component,str(release),attempts=60 if component=='backend' else 30)
"""
    require(source.count(block) == 1 and source.count('nexgrid_blue_green.restore(') == 1,
            'UNRECOGNISED_RELEASE_BROKER')
    for anchor in ("    record_deployment(component,release,manifest,previous,state)\n",
                   "    if committed:\n        try: health(component,transaction['candidate'],attempts=15)\n        except Exception: committed=False\n"):
        require(source.count(anchor) == 1, 'MISSING_RELEASE_COMPLETION')
        guard = 'committed and ' if 'if committed:' in anchor else ''
        source = source.replace(anchor, anchor + """    if """ + guard + """transaction.get('bg') == 'serving':
        trusted(Path(__file__).with_name('nexgrid_blue_green.py'))
        import nexgrid_blue_green
        nexgrid_blue_green.finish(sys.modules[__name__],transaction)
""")
    return source.replace(block, """        if component=='backend' and previous and not probe:
            trusted(Path(__file__).with_name('nexgrid_blue_green.py'))
            import nexgrid_blue_green
            nexgrid_blue_green.cutover(sys.modules[__name__],transaction,manifest)
        else:
""" + ''.join('    ' + line for line in block.splitlines(keepends=True)))


def install():
    require(Path('/var/lib/cloud/data/instance-id').read_text().strip() == 'i-07b4ca702d8ae0325',
            'NOT_APPROVED_PRODUCTION_HOST')
    require(not any(p.exists() or p.is_symlink() for p in (
        BACKUP, MODULE, ROUTES, GRACE, CD / 'transaction.json', CD / 'HALTED.json'))
        and not list(Path('/run').glob('nexgrid-bg-*.map')), 'CHECK_PRODUCTION_STATE')
    state = json.loads((CD / 'state.json').read_text())
    require(state['backend']['sha'] == '972d13c4bb395a68cf34f5d9c447a42657282516'
            and state['backend']['build'] == 127 and state['pc']['build'] == 55, 'BASELINE_CHANGED')
    for path, expected in {
        **SITES,
        BROKER: '0a87116d5fbe6a9d02122eb86e2357c0078e9edd316aeacfc72abdf6cb9708c3',
        Path('/etc/systemd/system/nexgrid-gray-backend.service'): '291b17156d47297e65a6f4f56ce694e755c886fc4a19e6fdf26ea413b1883286',
        Path('/etc/systemd/system/nexgrid-gray-pc.service'): '5f19851177d616acb21278f0aaa8b7ced48efdc330c5e96d0d83adf3fd011e8b',
    }.items():
        require(not path.is_symlink() and path.stat().st_uid == 0 and not path.stat().st_mode & 0o022
                and hashlib.sha256(path.read_bytes()).hexdigest() == expected, 'REVIEW_CHANGED_FILE:' + str(path))
    for unit in ('nginx', 'nexgrid-gray-pc', 'nexgrid-gray-backend'):
        run('systemctl', 'is-active', unit)
    run('nginx', '-t')
    module = Path(__file__).with_name(MODULE.name).read_text()
    patched = patch(BROKER.read_text())
    compile(module, str(MODULE), 'exec')
    compile(patched, str(BROKER), 'exec')
    BACKUP.mkdir(mode=0o700)
    for path in (BROKER, *SITES):
        shutil.copy2(path, BACKUP / path.name)
    try:
        write(MODULE, module, 0o600)
        write(GRACE, '[Service]\nEnvironment=SERVER_SHUTDOWN=graceful\n', 0o644)
        run('systemctl', 'daemon-reload')
        write(ROUTES, MAP, 0o644)
        for path in SITES:
            text = path.read_text().replace('location ^~ /ws/ {',
                                           'location ^~ /ws/ {\n        proxy_socket_keepalive on;')
            for name, port in [('api', 8110), ('pc', 3002)]:
                text = text.replace(f'proxy_pass http://127.0.0.1:{port};',
                                    'proxy_next_upstream off;\n        proxy_pass http://$nexgrid_bg_' + name + ';')
            write(path, text, 0o644)
        run('nginx', '-t')
        run('systemctl', 'reload', 'nginx')
        write(BROKER, patched, 0o600)
    except Exception:
        for path in (BROKER, *SITES):
            old = BACKUP / path.name
            write(path, old.read_text(), old.stat().st_mode & 0o777)
        for path in (ROUTES, GRACE, MODULE):
            path.unlink(missing_ok=True)
        run('nginx', '-t')
        run('systemctl', 'reload', 'nginx')
        run('systemctl', 'daemon-reload')
        raise


if __name__ == '__main__':
    os.umask(0o077)
    with open('/run/lock/nexgrid-prod-retention.lock', 'a') as shared, (CD / 'lock').open('a') as lock:
        for handle in (shared, lock):
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        install()
