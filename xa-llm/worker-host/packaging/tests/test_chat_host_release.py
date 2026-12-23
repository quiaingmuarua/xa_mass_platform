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

PACKAGING = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(PACKAGING))
import chat_host_release as release
from chat_host_assets.reference import install


def docker_save(path):
    layer = b"fixture layer"
    config = release.encoded({"os": "linux", "architecture": "amd64", "rootfs": {
        "type": "layers", "diff_ids": ["sha256:" + hashlib.sha256(layer).hexdigest()]}})
    with tarfile.open(path, "w") as archive:
        for name,data in (("cfg.json",config),("one.tar",layer),("manifest.json",release.encoded(
                [{"Config":"cfg.json","RepoTags":["local:source"],"Layers":["one.tar"]}]))):
            release.add(archive,name,data)


class StandaloneReleaseTest(unittest.TestCase):
    def test_reference_resolves_only_the_selected_channel_endpoint(self):
        url = "http://127.0.0.1:8080/v1/messages"
        config = {"apiProviders": {"local": {"endpoint": url}}}
        self.assertEqual(url, install.reference_endpoint(config, {"apiProvider": "local"}))
        with self.assertRaises(ValueError):
            install.reference_endpoint(config, {"endpoint": url})
        with self.assertRaises(ValueError):
            install.reference_endpoint(config, {"apiProvider": "local", "endpoint": url})
        with self.assertRaises(ValueError):
            install.reference_endpoint(config, {"apiProvider": "missing"})

    def test_only_reviewed_provider_channels_can_be_installed(self):
        sample = json.loads((PACKAGING.parent / "worker.example.json").read_text())
        config = install.configuration(sample, None, "https://workers.example", "host-a")
        self.assertTrue(config["requireQualifiedChannels"])
        for name, p in config["providers"].items():
            channel = config["apiProviders"][p["apiProvider"]]
            self.assertEqual((channel["definitionId"], channel["definitionRevision"]), ("qwen-host", 1))
            self.assertEqual(channel["authentication"], "none")
            self.assertEqual(channel["modelMapping"], {m: m for m in ("qwen3-0.6b", "qwen3-1.7b")})
            self.assertNotIn("endpoint", p)
            self.assertEqual(channel["endpoint"], sample["providers"][name]["endpoint"])
            self.assertEqual(p["models"], sample["providers"][name]["models"])
        for legacy in (dict(sample, gatewayCredentialFile="gateway.json"),
                       dict(config, gatewayCredentialFile="gateway.json"), dict(config, requireQualifiedChannels=False)):
            with self.assertRaisesRegex(ValueError, "Migrate"):
                install.configuration(sample, legacy, None, None)
        with tempfile.TemporaryDirectory() as tmp, patch.object(install, "ETC", Path(tmp)):
            key = Path(tmp) / "external.key"
            key.write_bytes(b"xak_initial_key\r\n")
            with self.assertRaises(ValueError):
                install.runtime_credential(config, first=True)
            path, data = install.runtime_credential(config, first=True, provider_file=key)
            self.assertEqual(path, Path(tmp) / "provider.key")
            path.write_bytes(data)
            self.assertEqual(install.runtime_credential(config, first=False), (path, data))
            config["providers"]["provider-a"]["clientWorkerKeys"] = ["original-a", "original-b"]
            before = json.dumps(config)
            self.assertIs(install.configuration(sample, config, None, None), config)
            with self.assertRaisesRegex(ValueError, "different identity"):
                install.configuration(sample, config, None, "new-host")
            key.write_bytes(b"xak_replacement")
            self.assertEqual(install.runtime_credential(config, first=False, provider_file=key), (path, key.read_bytes()))
            self.assertEqual(json.dumps(config), before)
            self.assertNotIn("xak_", before)

    def test_bad_provider_credentials_and_destinations_are_rejected_before_install(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(install, "ETC", Path(tmp)):
            key = Path(tmp) / "input"
            config = dict(providerAccessKeyFile="provider.key", statusFile="status.json")
            for bad in (b"", b"secret", b"xak_secret_one\nxak_secret_two", b"xak_secret_one ",
                        b"xak_secret_one\n\n", b"\xff", b"xak_" + b"a" * 129):
                key.write_bytes(bad)
                with self.assertRaisesRegex(ValueError, "^Invalid Worker credential file$"):
                    install.runtime_credential(config, first=True, provider_file=key)
            key.write_bytes(b"xak_valid_key")
            for name in ("worker.json", "..", "../key", "/key", "status.json"):
                with self.assertRaises(ValueError):
                    install.runtime_credential(dict(config, providerAccessKeyFile=name), first=False, provider_file=key)
            with self.assertRaisesRegex(ValueError, "combine"):
                install.runtime_credential(dict(config, gatewayCredentialFile="gateway.json"), first=False)
            self.assertFalse((Path(tmp) / "provider.key").exists())

    def test_host_joins_existing_runtime_and_keeps_its_registration_keys(self):
        sample=json.loads((PACKAGING.parent / "worker.example.json").read_text())
        c=install.configuration(sample,None,"https://workers.example","external-a")
        self.assertEqual(c["hostKey"],"external-a")
        self.assertEqual(list(c["providers"]), list(sample["providers"]))
        self.assertEqual(c["providerAccessKeyFile"], "provider.key")
        self.assertNotIn("gatewayCredentialFile", c)
        self.assertIs(install.configuration(sample,c,None,None),c)
        with self.assertRaisesRegex(ValueError,"identity"):
            install.configuration(sample,c,None,"external-b")
        with self.assertRaisesRegex(ValueError,"HTTPS"):
            install.configuration(sample,None,"http://workers.example","external-a")

    def test_kit_contains_the_verified_standalone_jar_and_independent_images(self):
        with tempfile.TemporaryDirectory() as d:
            work=Path(d); c=work/"candidate"; c.mkdir()
            (c/"llm-worker.jar").write_bytes(b"tested-bytes")
            sample=PACKAGING.parent / "worker.example.json"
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
                root = release.host_name(args.version).removesuffix(".zip") + "/"
                self.assertIn(root+"reference/install.py", z.namelist())
                self.assertNotIn(root+"install.py", z.namelist())
                self.assertNotIn(b"docker.service",z.read(root+"systemd/xa-mass-llm-worker.service"))
                self.assertEqual(z.read(root+"reference/worker.example.json"),sample.read_bytes())
                self.assertIn("providerAccessKeyFile",json.loads(z.read(root+"worker.example.json")))
                self.assertEqual([name for name in z.namelist() if name.endswith(".jar")], [root+"llm-worker.jar"])
                self.assertFalse(any("upgrade_host" in n or "gateway.json" in n or "provider.key" in n for n in z.namelist()))

    def test_engine_identity_is_compared_by_type(self):
        desc={"configDigest":"sha256:"+("1"*64),"manifestDigest":"sha256:"+("2"*64),
              "indexDigest":"sha256:"+("3"*64),"tag":"xa-mass/provider:test"}
        for field,kind in (("configDigest",None),("manifestDigest","manifest"),("indexDigest","index")):
            info=dict(Os="linux",Architecture="amd64",Id=desc[field])
            if kind: info["Descriptor"]=dict(mediaType=release.OCI+kind+".v1+json",digest=desc[field])
            with patch.object(install.subprocess,"check_output",return_value=json.dumps([info]).encode()):
                self.assertEqual(install.loaded_image(desc),desc[field])
