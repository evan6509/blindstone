#!/usr/bin/python3 -B
"""Validate the final child cwd and launch only known test JVMs."""
import json
import os
from pathlib import Path
import sys

from gametest_config import ConfigError, locked_attestation_current_directory, refuse


def valid_launch(root, task, args):
    # Gradle supplies the locale and file encoding. Match the remaining JVM
    # options and main class exactly, including the single Loom classpath file.
    args = [arg for arg in args if arg.split('=', 1)[0] not in
            {'-Dfile.encoding', '-Duser.country', '-Duser.language', '-Duser.variant'}]
    if task == ':prepareAdmission':
        return (len(args) == 4 and args[0] == '-cp' and
                args[1].startswith(str(root / 'build/classes/java/admission') + os.pathsep) and
                args[2:] == ['com.evanchubbuck.blindstone.admission.AdmissionMetadata',
                             str(root / 'build/admission-metadata.json')])
    expected = {
        '-Dblindstone.development=true', '-Dfabric-api.gametest',
        f'-Dfabric-api.gametest.report-file={root}/build/gametest-results.xml',
        f'-Dfabric.dli.config={root}/.gradle/loom-cache/launch.cfg',
        '-Dfabric.dli.env=server', '-Dfabric.dli.main=net.fabricmc.loader.impl.launch.knot.KnotServer',
        f'@{root}/build/loom-cache/argFiles/runGametest',
        '--sun-misc-unsafe-memory-access=allow', '--enable-native-access=ALL-UNNAMED',
    }
    return (task == ':runGametest' and args[-2:] == ['net.fabricmc.devlaunchinjector.Main', 'nogui']
            and len(args) == len(expected) + 2 and set(args[:-2]) == expected)


def main():
    try:
        task = os.environ.get('BLINDSTONE_TEST_TASK')
        if task:
            from guarded_java import ROOT, run
            from gametest_config import prepare
            args = sys.argv[1:]
            java = Path(os.environ.get('BLINDSTONE_TEST_JAVA', ''))
            if not java.is_absolute() or java.name != 'java':
                return refuse()
            if not valid_launch(ROOT, task, args):
                return refuse()
            if task == ':prepareAdmission':
                if Path.cwd() != ROOT / 'build':
                    return refuse()
                return run(java, args, 25467, ROOT / 'build' / ('metadata-guard-' + str(os.getpid())))
            prepare(Path.cwd(), Path.cwd() / 'server.properties')
        with locked_attestation_current_directory() as result:
            print(json.dumps(result, sort_keys=True), flush=True)
            if task:
                return run(java, args, 25467, Path.cwd() / ('guard-' + str(os.getpid())),
                           require_bind=True, require_connect=True)
            print('Java startup remains quarantined without a recognized Gradle test task',
                  file=sys.stderr, flush=True)
    except (ConfigError, OSError, ValueError, RuntimeError):
        # Explicit refusal propagation; never emit a success/handoff message.
        return refuse()
    return 125


if __name__ == '__main__':
    sys.exit(main())
