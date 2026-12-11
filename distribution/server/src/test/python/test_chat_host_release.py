"""Release format and machine-local configuration tests. Real inference runs on the archive consumer."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import zipfile

SERVER = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(SERVER))
import chat_host_release as release
from chat_host_assets import install


def docker_save(path):
    layer = b"fixture layer"
    config = release.encoded({"os": "linux", "architecture": "amd64", "rootfs": {
        "type": "layers", "diff_ids": ["sha256:" + hashlib.sha256(layer).hexdigest()]}})
    with tarfile.open(path, "w") as archive:
        for name,data in (("cfg.json",config),("one.tar",layer),("manifest.json",release.encoded(
                [{"Config":"cfg.json","RepoTags":["local:source"],"Layers":["one.tar"]}]))):
            release.add(archive,name,data)


class StandaloneReleaseTest(unittest.TestCase):
    def test_host_joins_existing_runtime_and_keeps_its_registration_keys(self):
        sample=json.loads((SERVER.parents[1]/"integrations/chat-preview/worker.example.json").read_text())
        c=install.configuration(sample,None,"https://workers.example","external-a")
        self.assertEqual(c["hostKey"],"external-a")
        self.assertEqual(c["providers"],sample["providers"])
        self.assertEqual(c["gatewayCredentialFile"],"gateway.json")
        self.assertIs(install.configuration(sample,c,None,None),c)
        with self.assertRaisesRegex(ValueError,"identity"):
            install.configuration(sample,c,None,"external-b")
        with self.assertRaisesRegex(ValueError,"HTTPS"):
            install.configuration(sample,None,"http://workers.example","external-a")

    def test_kit_contains_the_verified_standalone_jar_and_independent_images(self):
        with tempfile.TemporaryDirectory() as d:
            work=Path(d); c=work/"candidate"; c.mkdir()
            (c/"llm-worker.jar").write_bytes(b"tested-bytes")
            sample=SERVER.parents[1]/"integrations/chat-preview/worker.example.json"
            (c/"worker.example.json").write_bytes(sample.read_bytes())
            commit="a"*40
            (c/"manifest.json").write_bytes(release.encoded({"gitCommit":commit,"producerAttempt":2,"previewSha256":"b"*64,
                "sha256":{n:release.file_hash(c/n) for n in ("llm-worker.jar","worker.example.json")}}))
            out=work/"out"; args=argparse.Namespace(version="4.19.0",commit=commit,candidate=c,output=out,
                        run_id=7,attempt=3,image_small="small",image_large="large")
            with patch.object(release.subprocess,"run",side_effect=lambda argv,**kwargs:docker_save(argv[4])):
                release.build(args)
            m=release.inspect_kit(out/release.host_name(args.version),args.version,commit)
            self.assertEqual(m["proof"],dict(runId=7,producerAttempt=3,previewAttempt=2,previewSha256="b"*64))
            self.assertEqual(len(list(out.iterdir())),6)
            for im in m["images"].values():
                release.verify_image(out/im["asset"],im)
                with self.assertRaises(ValueError):
                    release.verify_image(out/im["asset"],dict(im,configDigest=im["manifestDigest"]))
                with self.assertRaisesRegex(ValueError,"fingerprint"):
                    release.verify_image(out/im["asset"],dict(im,sha256="f"*64))
            with self.assertRaisesRegex(ValueError,"identity"):
                release.inspect_kit(out/release.host_name(args.version),args.version,"e"*40)
            with zipfile.ZipFile(out/release.host_name(args.version)) as z:
                self.assertTrue(any(n.endswith("/install.py") for n in z.namelist()))
                self.assertFalse(any("upgrade_host" in n or "gateway.json" in n for n in z.namelist()))

    def test_engine_identity_is_compared_by_type(self):
        desc={"configDigest":"sha256:"+("1"*64),"manifestDigest":"sha256:"+("2"*64),
              "indexDigest":"sha256:"+("3"*64),"tag":"xa-mass/provider:test"}
        for field,kind in (("configDigest",None),("manifestDigest","manifest"),("indexDigest","index")):
            info=dict(Os="linux",Architecture="amd64",Id=desc[field])
            if kind: info["Descriptor"]=dict(mediaType=release.OCI+kind+".v1+json",digest=desc[field])
            with patch.object(install.subprocess,"check_output",return_value=json.dumps([info]).encode()):
                self.assertEqual(install.loaded_image(desc),desc[field])
