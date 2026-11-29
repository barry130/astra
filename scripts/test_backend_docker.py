from pathlib import Path
import shlex
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
POM_NAMESPACE = {'maven': 'http://maven.apache.org/POM/4.0.0'}


def stage_backend_sources(destination):
    builder_started = False
    for line in (ROOT / 'astral-server/Dockerfile').read_text(encoding='utf-8').splitlines():
        instruction = line.strip()
        if instruction.startswith('FROM '):
            if builder_started:
                break
            builder_started = True
        if not builder_started or not instruction.startswith('COPY '):
            continue
        _, source_name, target_name = shlex.split(instruction)
        source = ROOT / source_name
        target = destination / target_name
        if source.is_dir():
            shutil.copytree(source, target, dirs_exist_ok=True)
        else:
            if target_name.endswith('/') or target_name == '.':
                target = target / source.name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)


class BackendDockerContextTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fixture = tempfile.TemporaryDirectory(prefix='astral-backend-context-')
        cls.addClassCleanup(cls.fixture.cleanup)
        cls.context = Path(cls.fixture.name)
        stage_backend_sources(cls.context)
        cls.modules = [
            entry.text
            for entry in ET.parse(cls.context / 'pom.xml').findall(
                'maven:modules/maven:module', POM_NAMESPACE
            )
        ]

    def test_builder_contains_every_reactor_pom(self):
        self.assertTrue(self.modules)
        for module in self.modules:
            with self.subTest(module=module):
                self.assertTrue(
                    (self.context / module / 'pom.xml').is_file(),
                    f'Docker builder is missing {module}/pom.xml',
                )
        self.assertTrue((self.context / '.mvn/settings.xml').is_file())

    def test_builder_contains_every_reactor_source_and_resource(self):
        for module in self.modules:
            with self.subTest(module=module):
                source = ROOT / module / 'src'
                expected = {
                    path.relative_to(source): path.read_bytes()
                    for path in source.rglob('*') if path.is_file()
                }
                staged = self.context / module / 'src'
                actual = {
                    path.relative_to(staged): path.read_bytes()
                    for path in staged.rglob('*') if path.is_file()
                }
                self.assertEqual(
                    expected.keys(), actual.keys(),
                    f'Docker builder has incomplete sources for {module}',
                )
                self.assertTrue(
                    all(actual[path] == content for path, content in expected.items()),
                    f'Docker builder has changed source content for {module}',
                )


if __name__ == '__main__':
    unittest.main()
