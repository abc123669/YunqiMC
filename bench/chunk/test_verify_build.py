"""Offline build-gate tests. Synthetic archives only; no Java or game data needed."""
import hashlib
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

import verify_build as gate


class VerifyBuildTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name).resolve()
        self.clip = self.base / "fixture.jar"
        self.server = self.base / "versions/1.21.11/yunqimc-1.21.11.jar"
        self.api = self.base / "libraries/api.jar"
        self.server.parent.mkdir(parents=True)
        self.api.parent.mkdir()
        self.api.write_bytes(b"synthetic API")
        self.commit = "abc1234" + "0" * 33
        with ZipFile(self.server, "w") as server:
            server.writestr("META-INF/MANIFEST.MF",
                           f"Main-Class: {gate.MAIN}\r\nBrand-Id: yunqimc:yunqimc\r\nBrand-Name: YunqiMC\r\n"
                           "Implementation-Title: YunqiMC\r\nImplementation-Version: 1.21.11-DEV-\r\n abc1234\r\n"
                           "Git-Commit: abc1234\r\n\r\nName: other\r\nBrand-Name: Ignored\r\n")
            server.writestr(gate.TARGET, b"synthetic class")
        patch = b"BSDIFF40fixture"
        source = "1.21.11/server-1.21.11.jar"
        target = "1.21.11/" + self.server.name
        digest = gate.digest(self.server)
        self.files = {
            "MANIFEST.MF": "Main-Class: io.papermc.paperclip.Main\n",
            "main-class": gate.MAIN,
            "download-context": gate.MOJANG + "\tunused\tfixture.jar",
            "versions.list": f"{digest}\t1.21.11\t{target}\n",
            "libraries.list": gate.digest(self.api) + "\tdev.yunqimc:yunqimc-api:1.21.11-R0.1-SNAPSHOT\tapi.jar\n",
            "versions/" + source + ".patch": patch,
            "patches.list": f"versions\t{gate.VANILLA_SERVER}\t{hashlib.sha256(patch).hexdigest()}\t{digest}"
                            f"\t{source}\t{source}.patch\t{target}\n",
        }

    def inspect(self, *, commit=None, sha=None):
        with ZipFile(self.clip, "w") as clip:
            for key, value in self.files.items():
                clip.writestr("META-INF/" + key, value)
        return gate.inspect(self.clip, "yunqi", sha or gate.digest(self.clip), commit or self.commit)

    def test_manifest_folding_and_separate_api(self):
        build = self.inspect()
        self.assertEqual(build.version, "1.21.11-DEV-abc1234")
        self.assertEqual(build.api, self.api)

    def test_wrong_clip_hash_or_commit(self):
        with self.assertRaisesRegex(ValueError, "Paperclip SHA-256"):
            self.inspect(sha="0" * 64)
        with self.assertRaisesRegex(ValueError, "commit prefix"):
            self.inspect(commit="0" * 40)
        with self.assertRaisesRegex(ValueError, "40-digit"):
            self.inspect(commit="abc1234")

    def test_reject_unexpected_version_contents(self):
        self.files["versions/1.21.11/other.jar"] = b"not a patch"
        with self.assertRaisesRegex(ValueError, "patch-only"):
            self.inspect()

    def test_patch_or_extracted_data_mismatch(self):
        self.files["versions/1.21.11/server-1.21.11.jar.patch"] = b"BSDIFF40changed"
        with self.assertRaisesRegex(ValueError, "patch data"):
            self.inspect()
        self.server.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            self.inspect()

    def test_reject_corrupt_dependency(self):
        self.api.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            self.inspect()

    def test_reject_repeated_or_escaping_classpath(self):
        row = self.files["libraries.list"]
        self.files["libraries.list"] = row * 2
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            self.inspect()
        for path in ("../api.jar", "/api.jar", "C:/api.jar", "..\\api.jar", "*.jar"):
            with self.subTest(path=path):
                self.files["libraries.list"] = row.replace("api.jar", path)
                with self.assertRaisesRegex(ValueError, "path"):
                    self.inspect()


if __name__ == "__main__":
    unittest.main()
