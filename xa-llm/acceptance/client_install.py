"""Exercise the application artifact in a fresh environment, outside the checkout."""
from contextlib import contextmanager
from importlib import metadata
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import venv


@contextmanager
def installed_client(wheel, evidence):
    with tempfile.TemporaryDirectory(prefix="xa-llm-client-") as directory:
        root = Path(directory)
        if wheel is None:
            subprocess.run([sys.executable, "-m", "pip", "wheel", "--no-deps", "-w", str(root),
                            str(Path(__file__).resolve().parents[1] / "client")], check=True, cwd=root)
            wheel, = root.glob("xa_llm-*.whl")
        wheel = wheel.resolve()
        if not wheel.is_file() or not wheel.name.startswith("xa_llm-") or wheel.suffix != ".whl":
            raise ValueError("Expected an XA LLM wheel")
        sha = hashlib.sha256(wheel.read_bytes()).hexdigest()
        venv.create(root / "venv", with_pip=True)
        scripts = root / "venv" / ("Scripts" if os.name == "nt" else "bin")
        python = scripts / ("python.exe" if os.name == "nt" else "python")
        subprocess.run([python, "-I", "-m", "pip", "install", "--no-index", "--no-deps", str(wheel)],
                       cwd=root, check=True, stdout=subprocess.DEVNULL)
        site = subprocess.check_output([python, "-I", "-c",
            "import sysconfig; print(sysconfig.get_path('purelib'))"], cwd=root, text=True).strip()
        sys.path.insert(0, site)
        try:
            import xa_llm
            if not Path(xa_llm.__file__).resolve().is_relative_to(Path(site).resolve()):
                raise RuntimeError("Consumer did not load from the isolated installation")
            evidence["client"] = {"version": metadata.version("xa-llm"), "wheelSha256": sha}
            yield scripts
        finally:
            sys.path.remove(site)


def cli(scripts, base, key, *args, prompt=None):
    # Keep Java, the checkout and unrelated credentials out of the CLI process.
    env = {k: os.environ[k] for k in ("SYSTEMROOT", "TEMP", "TMP", "LANG") if k in os.environ}
    env.update(PATH=str(scripts), PYTHONUTF8="1", XA_MASS_BASE_URL=base, XA_MASS_API_KEY=key)
    entry = scripts / ("xa-llm.exe" if os.name == "nt" else "xa-llm")
    result = subprocess.run([entry, *args], input=prompt or "", cwd=scripts.parent.parent, env=env,
                            encoding="utf-8", capture_output=True, timeout=35)
    if key in result.stderr or key in result.stdout:
        raise RuntimeError("Client leaked an access key")
    return result
