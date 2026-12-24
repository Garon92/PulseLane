#!/usr/bin/env python3
"""Create or verify the persistent local APK signing identity. Never replace an existing key."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import ssl
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
DESTINATION = ROOT / ".local/signing"
ALIAS = "pulselane"
KEY_NAME = "pulselane-release.p12"


def keytool(arguments, password):
    executable = Path(os.environ["JAVA_HOME"]) / "bin/keytool"
    environment = dict(os.environ, PULSE_SIGNING_PASSWORD=password)
    result = subprocess.run([str(executable), *arguments, "-storepass:env", "PULSE_SIGNING_PASSWORD"],
                            env=environment, capture_output=True, text=True, timeout=120)
    if result.returncode:
        raise RuntimeError("Private signing verification failed: " + result.stderr.strip())
    return result.stdout


def verify(directory):
    props_file = directory / "keystore.properties"
    if not props_file.is_file() or not (directory / KEY_NAME).is_file():
        raise RuntimeError("Incomplete signing directory; refusing to replace any existing identity")
    props = dict(line.split("=", 1) for line in props_file.read_text().splitlines() if line and not line.startswith("#"))
    if props.get("keyAlias") != ALIAS or props.get("storeFile") != f".local/signing/{KEY_NAME}":
        raise RuntimeError("Unexpected signing identity configuration; refusing to replace it")
    certificate = keytool(["-exportcert", "-rfc", "-alias", ALIAS, "-keystore", str(directory / KEY_NAME)], props["storePassword"])
    fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(certificate)).hexdigest()
    identity_file = directory / "identity.json"
    if identity_file.exists() and json.loads(identity_file.read_text())["certificate_sha256"] != fingerprint:
        raise RuntimeError("The key no longer matches its stored certificate identity")
    return fingerprint


def main():
    ROOT.joinpath(".local").mkdir(exist_ok=True)
    if not DESTINATION.exists():
        # Commit the key and credentials together; a failed keytool never leaves half an identity.
        with tempfile.TemporaryDirectory(prefix=".signing-", dir=ROOT / ".local") as temporary:
            directory = Path(temporary)
            os.chmod(directory, 0o700)
            password = secrets.token_urlsafe(40)
            keytool(["-genkeypair", "-noprompt", "-alias", ALIAS, "-keystore", str(directory / KEY_NAME),
                     "-storetype", "PKCS12", "-keyalg", "RSA", "-keysize", "3072", "-validity", "36500",
                     "-dname", "CN=PulseLane, OU=Private, O=Local, C=CZ",
                     "-keypass:env", "PULSE_SIGNING_PASSWORD"], password)
            properties = (f"storeFile=.local/signing/{KEY_NAME}\nstoreType=PKCS12\nkeyAlias={ALIAS}\n"
                          f"storePassword={password}\nkeyPassword={password}\n")
            (directory / "keystore.properties").write_text(properties)
            fingerprint = verify(directory)
            (directory / "identity.json").write_text(json.dumps({"alias": ALIAS, "certificate_sha256": fingerprint}, indent=2) + "\n")
            for child in directory.iterdir():
                os.chmod(child, 0o600)
                with child.open("rb") as stream:
                    os.fsync(stream.fileno())
            # os.rename refuses a nonempty destination; never delete or overwrite an existing key.
            directory.rename(DESTINATION)
        print("Created persistent private APK signing identity.")
    fingerprint = verify(DESTINATION)
    if DESTINATION.stat().st_mode & 0o077 or any(p.stat().st_mode & 0o077 for p in DESTINATION.iterdir()):
        raise RuntimeError("Signing files must remain accessible only to their owner")
    print("Certificate SHA-256: " + fingerprint)


if __name__ == "__main__":
    main()
