"""PPK v2 / v3 files with a non-ASCII passphrase (UTF-8 bytes, as PuTTY uses), reusing the
PPK writer of gen_extra.py."""
import os, sys

from cryptography.hazmat.primitives.asymmetric import ed25519, rsa

OUT = sys.argv[1]
src = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "gen_extra.py"), encoding="utf-8").read()
exec(src[:src.index("keys = {")].replace("OUT = sys.argv[1]", ""))
U = "pässwörd 密码 ✓"
for v in (2, 3):
    for name, key in (("ed25519", ed25519.Ed25519PrivateKey.generate()), ("rsa2048", rsa.generate_private_key(65537, 2048))):
        with open(os.path.join(OUT, f"uni-ppk{v}-{name}"), "w", encoding="utf-8") as f:
            f.write(ppk(key, v, U, f"uni ppk{v} {name}"))
