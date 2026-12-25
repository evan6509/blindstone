"""Launch a trusted test JVM with the loopback interposer and audit its process tree."""
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]


def command(java, args, port, output):
    output.mkdir(mode=0o700, parents=True, exist_ok=False)
    library = output / 'guard.so'
    subprocess.run(['cc', '-O2', '-Wall', '-Wextra', '-Werror', '-fPIC', '-shared',
                    str(ROOT / 'scripts/network_guard.c'), '-ldl', '-o', str(library)], check=True)
    hosts = output / 'hosts'
    hosts.write_text('127.0.0.1 localhost\n')
    # Separate traces per thread prevent interleaved syscall records. Restrict tracing
    # to process creation, applied filters and network destinations to limit overhead.
    return ['strace', '-ff', '--seccomp-bpf', '--kill-on-exit', '-s', '256', '-o', str(output / 'trace'),
            '-e', 'trace=execve,execveat,seccomp,bind,listen,connect,sendto,sendmsg,sendmmsg',
            '-E', f'LD_PRELOAD={library}', '-E', 'BLINDSTONE_GUARD_ADDRESS=127.0.0.1',
            '-E', f'BLINDSTONE_GUARD_PORT={port}', '-E', 'BLINDSTONE_GUARD_LOG=' + str(output / 'guard.log'),
            str(java), '-Djava.net.preferIPv4Stack=true', '-Djdk.net.hosts.file=' + str(hosts),
            '-XX:-UsePerfData', *args]


def audit(output, port, *, require_bind=False, require_connect=False):
    log = (output / 'guard.log').read_text().splitlines()
    match = re.fullmatch(r'READY seccomp-af-unix-socket pid=(\d+)', log[0] if log else '')
    if not match or log[1:2] != ['READY guard pid=' + match[1]]:
        raise ValueError('Missing JVM network guard')
    if any(line.startswith("DENY ") for line in log):
        raise ValueError("Blocked network call in JVM guard")
    root = (output / ('trace.' + match[1])).read_text()
    if not re.search(r'^execve\("[^"]+/bin/java",.* = 0$', root, re.M) or not re.search(
            r'^seccomp\(SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, .* = 0$', root, re.M):
        raise ValueError('Missing guarded Java execution or filter')
    endpoint = f'{{sa_family=AF_INET, sin_port=htons({port}), sin_addr=inet_addr("127.0.0.1")}}'
    binds = connects = listeners = 0
    for trace in output.glob('trace.*'):
        for line in trace.read_text().splitlines():
            if line.startswith(('connect(', 'bind(')):
                if endpoint not in line:
                    raise ValueError('Unexpected network destination in JVM trace')
                binds += int(line.startswith('bind(') and line.endswith('= 0'))
                connects += int(line.startswith('connect(') and ('EINPROGRESS' in line or line.endswith('= 0')))
            if line.startswith('listen(') and line.endswith('= 0'):
                listeners += 1
            if line.startswith(('sendto(', 'sendmsg(', 'sendmmsg(')):
                raise ValueError('Unexpected datagram or ancillary send in JVM trace')
    if (require_bind and not (binds and listeners)) or (require_connect and not connects):
        raise ValueError('Missing expected TCP activity')
    print(f'JVM loopback audit passed: binds={binds}, listens={listeners}, connects={connects}, '
          f'blocked calls={sum(line.startswith("DENY ") for line in log)}', flush=True)


def run(java, args, port, output, **checks):
    result = subprocess.run(command(java, args, port, output))
    audit(output, port, **checks)
    return result.returncode
