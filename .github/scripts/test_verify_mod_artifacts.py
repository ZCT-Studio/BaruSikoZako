# SPDX-License-Identifier: MPL-2.0
# Copyright (c) 2026 ZCT Studio

"""verify_mod_artifacts.py 的单元测试"""

import json
import sys
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).parent))

import verify_mod_artifacts as verify_mod


def class_bytes(java_version):
    return b"\xca\xfe\xba\xbe\x00\x00" + (java_version + 44).to_bytes(2, "big")


class VerifyModArtifactsTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def write_fabric_mod(self, rel_path, java_version=25):
        target = self.root / rel_path
        target.parent.mkdir(parents=True, exist_ok=True)
        with ZipFile(target, "w") as jar:
            jar.writestr("fabric.mod.json", json.dumps({"id": "barusikozako", "depends": {}}))
            jar.writestr(verify_mod.BASE + "runtime/BackupService.class", class_bytes(java_version))

    def write_fabric_api(self, rel_path, java_version=25):
        target = self.root / rel_path
        target.parent.mkdir(parents=True, exist_ok=True)
        with ZipFile(target, "w") as jar:
            jar.writestr("fabric.mod.json", json.dumps({"id": "barusikozako_api", "depends": {"barusikozako": "*"}}))
            jar.writestr(verify_mod.BASE + "api/BackupService.class", class_bytes(java_version))

    def test_verify_no_api_only_mod_passes(self):
        rel = "mod/barusikozako-v1.5.1+fabric26.3.jar"
        self.write_fabric_mod(rel)
        job = {
            "target": "fabric26.3",
            "game": "26.3",
            "loader": "fabric",
            "platforms": ["fabric"],
            "assets": [{"component": "mod", "paths": [rel]}],
        }
        verify_mod.verify(job, self.root)

    def test_verify_no_mod_only_api_passes(self):
        rel = "api/barusikozako_api-v1.5.1+fabric26.3.jar"
        self.write_fabric_api(rel)
        job = {
            "target": "fabric26.3",
            "game": "26.3",
            "loader": "fabric",
            "platforms": ["fabric"],
            "assets": [{"component": "api", "paths": [rel]}],
        }
        verify_mod.verify(job, self.root)

    def test_verify_empty_assets_fails(self):
        job = {
            "target": "fabric26.3",
            "game": "26.3",
            "loader": "fabric",
            "platforms": ["fabric"],
            "assets": [],
        }
        with self.assertRaisesRegex(ValueError, "No assets planned"):
            verify_mod.verify(job, self.root)


if __name__ == "__main__":
    unittest.main()
