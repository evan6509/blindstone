"""Exercise the refusal paths without Gradle or a game process."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class LaunchQuarantine(unittest.TestCase):
    def test_ci_requires_guarded_evidence_and_explicit_manual_admission(self):
        workflow = (ROOT / '.github/workflows/ci.yml').read_text()
        self.assertLess(workflow.index('python3 scripts/run_isolated_tests.py --compare-jar'),
                        workflow.index('python3 scripts/release_assets.py package'))
        self.assertNotIn('runGametest', workflow)
        gate = workflow.index("if: github.event_name == 'workflow_dispatch' && inputs.admission_eula")
        self.assertLess(gate, workflow.index('prepareAdmission'))
        self.assertIn('python3 scripts/test_admission.py --accept-eula --development-denial', workflow)
        self.assertNotIn('continue-on-error:', workflow)

    def test_gradle_graph_refuses_all_unverified_javaexec_before_actions(self):
        source = ROOT / 'gradle/gametest-quarantine.gradle'
        self.assertTrue(source.is_file(), 'Missing task-graph launch interlock')
        self.assertIn("apply from: 'gradle/gametest-quarantine.gradle'", (ROOT / 'build.gradle').read_text())
        # Run only Groovy's interpreter with fake graph/task types, never Gradle.
        jdks = list((Path.home() / '.local/jdks').glob('temurin-25*/bin/java'))
        if os.environ.get('JAVA_HOME'):
            java = Path(os.environ['JAVA_HOME']) / 'bin/java'
            if java.is_file():
                jdks.append(java)
        groovy = list((Path.home() / '.gradle/wrapper/dists').glob('gradle-9.6.1-bin/*/gradle-9.6.1/lib/groovy-4*.jar'))
        if not jdks or not groovy:
            self.skipTest('Cached Java 25/Groovy unavailable; no download attempted')
        bootstrap = '''
class Launcher { String file = 'bin/java'; def get() { [executablePath: [asFile: file]] } }
class JavaExec { String path; def javaLauncher = new Launcher() }
def rootProject = [file: { it }]
class GradleException extends RuntimeException { GradleException(String message) { super(message) } }
def callbacks = []
def gradle = [taskGraph: [whenReady: { closure -> callbacks.add(closure) }]]
'''
        assertions = '''
assert callbacks.size() == 1
callbacks[0]([allTasks: [[path: ':compileJava'], [path: ':jar']]])
for (name in [':runGametest', ':renamedFixture', ':runSmoke', ':prepareAdmission']) {
    try {
        callbacks[0]([allTasks: [[path: ':compileJava'], new JavaExec(path: name)]])
        throw new AssertionError('JavaExec escaped quarantine: ' + name)
    } catch (GradleException expected) {
        assert expected.message.contains('Minecraft launch quarantined')
    }
}
for (name in [':runGametest', ':prepareAdmission']) {
    callbacks[0]([allTasks: [new JavaExec(path: name,
        javaLauncher: new Launcher(file: 'scripts/gametest_java_boundary.py'))]])
}
println 'all unverified JavaExec graphs refused'
'''
        directory = ROOT / 'build/guard-tests'
        directory.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=directory) as temp:
            fixture = Path(temp) / 'interlock.groovy'
            fixture.write_text(bootstrap + source.read_text() + assertions)
            result = subprocess.run([str(jdks[0]), '-XX:-UsePerfData', '-Djava.io.tmpdir=' + temp,
                                     '-cp', str(groovy[0]), 'groovy.ui.GroovyMain', str(fixture)],
                                    cwd=ROOT, capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('all unverified JavaExec graphs refused', result.stdout)


if __name__ == '__main__':
    unittest.main()
