"""Adds crafted openssh-key-v1 edge cases (security keys, checkint and padding faults) and
appends their cases to cases.json (step 3 of 3)."""
import base64, json, os, struct, sys

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, ed25519

OUT = sys.argv[1]


def s(b):
    if isinstance(b, str):
        b = b.encode()
    return struct.pack(">I", len(b)) + b


def armor(raw):
    t = base64.b64encode(raw).decode()
    return "-----BEGIN OPENSSH PRIVATE KEY-----\n" + "\n".join(t[i:i + 70] for i in range(0, len(t), 70)) + "\n-----END OPENSSH PRIVATE KEY-----\n"


def plain(pub, priv_fields, comment, check=(0x11223344, 0x11223344), pad_ok=True):
    inner = struct.pack(">II", *check) + priv_fields + s(comment)
    i = 1
    while len(inner) % 8:
        inner += bytes([i if pad_ok else 0])
        i += 1
    if pad_ok is None:
        inner += bytes(range(1, 9))
    return armor(b"openssh-key-v1\0" + s("none") + s("none") + s(b"") + struct.pack(">I", 1) + s(pub) + s(inner))


def w(name, text):
    with open(os.path.join(OUT, name), "w", encoding="utf-8", newline="") as f:
        f.write(text)


ed = ed25519.Ed25519PrivateKey.generate()
edpub = ed.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
seed = ed.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw, serialization.NoEncryption())
app = "ssh:"
sk_ed_pub = s("sk-ssh-ed25519@openssh.com") + s(edpub) + s(app)
w("craft-ossh-sk-ed25519", plain(sk_ed_pub, s("sk-ssh-ed25519@openssh.com") + s(edpub) + s(app) + b"\x01" + s(b"handle-bytes") + s(b""), "sk-ed"))
eck = ec.generate_private_key(ec.SECP256R1())
q = eck.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
sk_ec_pub = s("sk-ecdsa-sha2-nistp256@openssh.com") + s("nistp256") + s(q) + s(app)
w("craft-ossh-sk-ecdsa", plain(sk_ec_pub, s("sk-ecdsa-sha2-nistp256@openssh.com") + s("nistp256") + s(q) + s(app) + b"\x05" + s(b"handle") + s(b""), "sk-ec"))
ed_pub = s("ssh-ed25519") + s(edpub)
ed_priv = s("ssh-ed25519") + s(edpub) + s(seed + edpub)
w("craft-ossh-ed25519-checkint", plain(ed_pub, ed_priv, "checkint", check=(1, 2)))
w("craft-ossh-ed25519-badpad", plain(ed_pub, ed_priv, "badpad", pad_ok=False))
w("craft-ossh-ed25519-longpad", plain(ed_pub, ed_priv, "longpad", pad_ok=None))
w("craft-ossh-ed25519-ok", plain(ed_pub, ed_priv, "crafted ok"))

with open(os.path.join(OUT, "ppk3-ed25519-plain"), encoding="utf-8") as f:
    lines = f.read().split("\n")
lines = [("Private-MAC: " + ("0" * 64)) if l.startswith("Private-MAC: ") else l for l in lines]
w("ppk3-ed25519-plain-badmac", "\n".join(lines))

path = os.path.join(OUT, "cases.json")
d = json.load(open(path, encoding="utf-8"))
new = ["craft-ossh-sk-ed25519", "craft-ossh-sk-ecdsa", "craft-ossh-ed25519-checkint", "craft-ossh-ed25519-badpad",
       "craft-ossh-ed25519-longpad", "craft-ossh-ed25519-ok", "ppk3-ed25519-plain-badmac"]
d["files"] = sorted(set(d["files"]) | set(new))
for f in new:
    for p in ("", "wrong-pass", "pw-test"):
        d["cases"].append({"file": f, "passphrase": p, "comment": None})
json.dump(d, open(path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
print(len(d["files"]), len(d["cases"]))
