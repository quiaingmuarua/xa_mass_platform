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
        self.assertEqual(url, install.reference_endpoint(config, {"endpoint": url}))
        with self.assertRaises(ValueError):
            install.reference_endpoint(config, {"apiProvider": "local", "endpoint": url})
        with self.assertRaises(ValueError):
            install.reference_endpoint(config, {"apiProvider": "missing"})

    def test_419_basic_reinstall_keeps_registration_coordinates_and_existing_credential(self):
        sample = json.loads((PACKAGING.parent / "worker.example.json").read_text())
        existing = dict(sample, hostKey="existing-host", runtimeApiBaseUrl="https://workers.example",
                        gatewayCredentialFile="gateway.json", statusFile=install.STATUS)
        existing["providers"]["provider-a"]["clientWorkerKeys"] = ["original-a", "original-b"]
        before = json.dumps(existing)
        with tempfile.TemporaryDirectory() as tmp, patch.object(install, "ETC", Path(tmp)):
            path = Path(tmp) / "gateway.json"
            path.write_text('{"keyId":"old","secret":"fixture"}')
            preserved = install.configuration({}, existing, None, None)
            self.assertEqual(install.runtime_credential(preserved, first=False), (path, path.read_bytes()))
            self.assertEqual(json.dumps(preserved), before)
            with self.assertRaisesRegex(ValueError, "different identity"):
                install.configuration(sample, preserved, None, "new-host")
            with self.assertRaisesRegex(ValueError, "switch"):
                install.runtime_credential(preserved, first=False, provider_file=path)

    def test_first_install_and_rotation_preserve_mode_and_identity(self):
        sample = json.loads((PACKAGING.parent / "worker.example.json").read_text())
        with tempfile.TemporaryDirectory() as tmp, patch.object(install, "ETC", Path(tmp)):
            root = Path(tmp)
            key = root / "external.key"
            key.write_bytes(b"xak_initial_key\r\n")
            basic = root / "external.json"
            basic.write_text('{"keyId":"fixture","secret":"private"}')
            for provider, options, dest in [(True, {"provider_file": key}, "provider.key"),
                                            (False, {"basic_file": basic}, "gateway.json")]:
                config = install.configuration(sample, None, "https://workers.example", "host-a", provider=provider)
                self.assertEqual(config["providers"], sample["providers"])
                with self.assertRaises(ValueError):
                    install.runtime_credential(config, first=True)
                path, data = install.runtime_credential(config, first=True, **options)
                self.assertEqual(path, root / dest)
                path.write_bytes(data)
                self.assertEqual(install.runtime_credential(config, first=False), (path, data))
                self.assertIs(install.configuration(sample, config, None, None), config)
                wrong = {"basic_file": basic} if provider else {"provider_file": key}
                with self.assertRaisesRegex(ValueError, "switch"):
                    install.runtime_credential(config, first=False, **wrong)
                if provider:
                    key.write_bytes(b"xak_replacement")
                    self.assertEqual(install.runtime_credential(config, first=False, provider_file=key),
                                     (path, key.read_bytes()))
                    self.assertEqual(config["providerAccessKeyFile"], "provider.key")
                self.assertNotIn("xak_", json.dumps(config))
                self.assertNotIn("private", json.dumps(config))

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
