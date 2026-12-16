"""Install only on the reviewed TEST layout. Keep the original release gates and site policies."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess as sp

ROOT = Path('/srv/uvel-release')
BACKUP = ROOT / 'backups/bug1030-before-blue-green'
PROMOTER = ROOT / 'promote.py'
MODULE = ROOT / 'uvel_blue_green.py'
MAP = Path('/etc/nginx/conf.d/00-uvel-test-backend.conf')
GRACE = Path('/etc/systemd/system/uvel-api.service.d/98-test-graceful.conf')
RECOVERY = Path('/etc/systemd/system/uvel-deploy.service.d/98-backend-recovery.conf')
SITES = {
    Path('/etc/nginx/sites-available/uvel-services'): '316898de0bd53da4629a7862dc8b04e7c12713cb424988cf9310dc13645302fd',
    Path('/etc/nginx/conf.d/uvel-api-test.conf'): '1a08278b11b1731009b96aa2b0f06ea2091b29c16a8b98ca0ff50d9496ac2dc9',
    Path('/etc/nginx/uvel-payment-callbacks.conf'): '79403e2cd04b2c88007bcb58036fa03dddbba90a6cdbbcce848c80d38c9d115d',
}


def replace(path, content, mode=0o644):
    tmp = path.with_name(path.name + '.next')
    tmp.write_text(content)
    tmp.chmod(mode)
    os.replace(tmp, path)


def run(*args):
    sp.run(args, check=True)


def install():
    for path, expected in {
        **SITES,
        PROMOTER: 'bd0f2eeac1ea330fe71084b617a55884f34a0da2654b089f88c0e11dc8a8ae1a',
        Path('/etc/systemd/system/uvel-api.service'): '6ee145a013dd52b46c1b1d9d58cd26100fbf49fdd5ad6833d39ddf970c6a387d',
    }.items():
        if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            raise RuntimeError(f'Review changed TEST file first: {path}')
    if any(p.exists() for p in (BACKUP, MAP, GRACE, MODULE, RECOVERY, Path('/run/uvel-test-green.active.map'))):
        raise RuntimeError('Existing installation or backup found')
    for unit in ('uvel-api', 'nginx'):
        run('systemctl', 'is-active', unit)
    run('nginx', '-t')
    source = Path(__file__).with_name('uvel_blue_green.py').read_text()
    compile(source, str(MODULE), 'exec')
    # Move the same atomic symlink function ahead of candidate selection for crash recovery.
    code = PROMOTER.read_text()
    link = code[code.index('def link('):code.index('def rollback(')]
    hook = link + """if kind=='backend':
 import uvel_blue_green
 backend_lock=uvel_blue_green.begin(link)
 if '--recover-only' in sys.argv: raise SystemExit(0)
"""
    code = code.replace(link, '').replace('candidates=[', hook + 'candidates=[')
    check = next(line for line in code.splitlines() if line.startswith('ref=subprocess.check_output('))
    dispatch = """ def confirm_source():
  """ + check + """
  if ref!=manifest['commit']: raise RuntimeError('STALE_CANDIDATE_HELD')
 uvel_blue_green.promote(old,target,link,confirm_source)
 raise SystemExit(0)
"""
    code = code.replace('\nlink(current,target)\n', '\n' + dispatch + 'link(current,target)\n')
    if code.count('uvel_blue_green.promote(') != 1:
        raise RuntimeError('Unexpected promotion entry point')
    compile(code, str(PROMOTER), 'exec')
    BACKUP.mkdir(mode=0o700)
    for path in [PROMOTER, *SITES]:
        shutil.copy2(path, BACKUP / path.name)
    try:
        replace(MODULE, source, 0o600)
        replace(GRACE, '[Service]\nEnvironment=SERVER_SHUTDOWN=graceful\n')
        run('systemctl', 'daemon-reload')
        replace(MAP, """map $host $uvel_test_backend {
    default 127.0.0.1:8110;
    include /run/uvel-test-green.*.map;
}
""")
        for path in SITES:
            replace(path, path.read_text().replace('proxy_pass http://127.0.0.1:8110;',
                    'proxy_next_upstream off;\n  proxy_pass http://$uvel_test_backend;'))
        run('nginx', '-t')
        run('systemctl', 'reload', 'nginx')
        replace(PROMOTER, code, 0o700)
        # Interrupted backend handoffs recover even if the Jenkins fetcher is down.
        # The backend re-checks pending state before promotion; PC and Lite remain independent.
        RECOVERY.parent.mkdir(exist_ok=True)
        replace(RECOVERY, '[Service]\nExecStartPre=-/usr/bin/python3 /srv/uvel-release/promote.py backend --recover-only\n')
        run('systemctl', 'daemon-reload')
    except Exception:
        RECOVERY.unlink(missing_ok=True)
        run('systemctl', 'daemon-reload')
        for path in [PROMOTER, *SITES]:
            replace(path, (BACKUP / path.name).read_text(), (BACKUP / path.name).stat().st_mode & 0o777)
        for path in [MAP, GRACE, MODULE]:
            path.unlink(missing_ok=True)
        run('nginx', '-t')
        run('systemctl', 'reload', 'nginx')
        run('systemctl', 'daemon-reload')
        raise


if __name__ == '__main__':
    install()
