"""Adds PPK files, extra PKCS#8 variants and malformed inputs to the corpus, then writes
cases.json (step 2 of 3). Needs the `cryptography` package (with Argon2id) and `openssl`."""
import base64, hashlib, hmac, json, os, struct, subprocess, sys

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import dsa, ec, ed25519, rsa
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.kdf.argon2 import Argon2id
from cryptography.hazmat.primitives.serialization import PrivateFormat

OUT = sys.argv[1]
P = "pw-test"


def w(name, data):
    mode = "wb" if isinstance(data, bytes) else "w"
    with open(os.path.join(OUT, name), mode, **({} if mode == "wb" else {"encoding": "utf-8", "newline": ""})) as f:
        f.write(data)


def s(b):
    if isinstance(b, str):
        b = b.encode()
    return struct.pack(">I", len(b)) + b


def mpint(n):
    if n == 0:
        return s(b"")
    return s(n.to_bytes((n.bit_length() + 8) // 8, "big"))


def b64lines(b, width=64):
    t = base64.b64encode(b).decode()
    return [t[i:i + width] for i in range(0, len(t), width)]


def blobs(key):
    if isinstance(key, rsa.RSAPrivateKey):
        n = key.private_numbers()
        pub = s("ssh-rsa") + mpint(n.public_numbers.e) + mpint(n.public_numbers.n)
        return "ssh-rsa", pub, mpint(n.d) + mpint(n.p) + mpint(n.q) + mpint(n.iqmp)
    if isinstance(key, dsa.DSAPrivateKey):
        n = key.private_numbers()
        pn = n.public_numbers.parameter_numbers
        pub = s("ssh-dss") + mpint(pn.p) + mpint(pn.q) + mpint(pn.g) + mpint(n.public_numbers.y)
        return "ssh-dss", pub, mpint(n.x)
    if isinstance(key, ec.EllipticCurvePrivateKey):
        curve = {"secp256r1": "nistp256", "secp384r1": "nistp384", "secp521r1": "nistp521"}[key.curve.name]
        alg = "ecdsa-sha2-" + curve
        point = key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
        return alg, s(alg) + s(curve) + s(point), mpint(key.private_numbers().private_value)
    if isinstance(key, ed25519.Ed25519PrivateKey):
        raw = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        seed = key.private_bytes(serialization.Encoding.Raw, PrivateFormat.Raw, serialization.NoEncryption())
        return "ssh-ed25519", s("ssh-ed25519") + s(raw), s(seed)
    raise ValueError(key)


def ppk(key, version, passphrase, comment, argon=(8192, 8, 1), tamper=False):
    alg, pub, priv = blobs(key)
    enc = "aes256-cbc" if passphrase else "none"
    lines = [f"PuTTY-User-Key-File-{version}: {alg}", f"Encryption: {enc}", f"Comment: {comment}"]
    pl = b64lines(pub)
    lines += [f"Public-Lines: {len(pl)}"] + pl
    if passphrase:
        pad = 16 - len(priv) % 16
        if pad != 16:
            priv = priv + hashlib.sha1(priv).digest()[:pad] if version == 2 else priv + os.urandom(pad)
    if version == 3:
        if passphrase:
            salt = os.urandom(16)
            m, t, par = argon
            out = Argon2id(salt=salt, length=80, iterations=t, lanes=par, memory_cost=m).derive(passphrase.encode())
            key_, iv, mac_key = out[:32], out[32:48], out[48:]
            lines += ["Key-Derivation: Argon2id", f"Argon2-Memory: {m}", f"Argon2-Passes: {t}",
                      f"Argon2-Parallelism: {par}", f"Argon2-Salt: {salt.hex()}"]
        else:
            mac_key = b""
        digest = hashlib.sha256
    else:
        p = passphrase.encode()
        key_ = (hashlib.sha1(b"\0\0\0\0" + p).digest() + hashlib.sha1(b"\0\0\0\1" + p).digest())[:32]
        iv = b"\0" * 16
        mac_key = hashlib.sha1(b"putty-private-key-file-mac-key" + p).digest()
        digest = hashlib.sha1
    mac = hmac.new(mac_key, s(alg) + s(enc) + s(comment) + s(pub) + s(priv), digest).hexdigest()
    if tamper:
        mac = ("0" if mac[0] != "0" else "1") + mac[1:]
    body = priv
    if passphrase:
        e = Cipher(algorithms.AES(key_), modes.CBC(iv)).encryptor()
        body = e.update(priv) + e.finalize()
    vl = b64lines(body)
    lines += [f"Private-Lines: {len(vl)}"] + vl + [f"Private-MAC: {mac}"]
    return "\n".join(lines) + "\n"


keys = {
    "rsa2048": rsa.generate_private_key(65537, 2048),
    "dsa1024": dsa.generate_private_key(1024),
    "ecdsa256": ec.generate_private_key(ec.SECP256R1()),
    "ecdsa384": ec.generate_private_key(ec.SECP384R1()),
    "ecdsa521": ec.generate_private_key(ec.SECP521R1()),
    "ed25519": ed25519.Ed25519PrivateKey.generate(),
}
for name, key in keys.items():
    for v in (2, 3):
        w(f"ppk{v}-{name}-plain", ppk(key, v, "", f"ppk{v} {name}"))
        w(f"ppk{v}-{name}-enc", ppk(key, v, P, f"ppk{v} {name} enc"))
w("ppk2-rsa2048-badmac", ppk(keys["rsa2048"], 2, "", "bad mac", tamper=True))
w("ppk3-ed25519-enc-badmac", ppk(keys["ed25519"], 3, P, "bad mac", tamper=True))
w("ppk3-ed25519-ctrl-comment", ppk(keys["ed25519"], 3, "", "ops\x1b[31m red\x07 end"))
w("ppk3-ed25519-argon-memory-high", ppk(keys["ed25519"], 3, P, "dos", argon=(512 * 1024, 1, 1)))
w("ppk3-ed25519-argon-passes-high", ppk(keys["ed25519"], 3, P, "dos", argon=(8192, 65, 1)))


def osl(args, data):
    return subprocess.run(["openssl"] + args, input=data, capture_output=True, check=True).stdout


def p8(key):
    return key.private_bytes(serialization.Encoding.PEM, PrivateFormat.PKCS8, serialization.NoEncryption())


v1 = ["pkcs8", "-topk8", "-passout", "pass:" + P, "-v1", "PBE-SHA1-3DES"]
w("py-ec256-p8-pbes1-sha1-3des", osl(v1, p8(keys["ecdsa256"])))
w("py-ed25519-p8-pbes1-sha1-3des", osl(v1, p8(keys["ed25519"])))
w("py-dsa-p8-pbes1-sha1-3des", osl(v1, p8(keys["dsa1024"])))
w("py-dsa-p8-plain", p8(keys["dsa1024"]))
w("py-dsa-p8-pbes2", osl(["pkcs8", "-topk8", "-passout", "pass:" + P], p8(keys["dsa1024"])))
trad = keys["dsa1024"].private_bytes(serialization.Encoding.PEM, PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption())
w("py-dsa-pkcs1-plain", trad)
w("py-dsa-pkcs1-des3", osl(["dsa", "-des3", "-passout", "pass:" + P], trad))
w("py-dsa-pkcs1-aes128", osl(["dsa", "-aes128", "-passout", "pass:" + P], trad))
ec_trad = keys["ecdsa256"].private_bytes(serialization.Encoding.PEM, PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption())
w("py-ec256-params-aes128", osl(["ecparam", "-name", "prime256v1"], b"") + osl(["ec", "-aes128", "-passout", "pass:" + P], ec_trad))


def openssh_body(cipher, kdf, kdf_opts, extra=b""):
    raw = b"openssh-key-v1\0" + s(cipher) + s(kdf) + s(kdf_opts) + struct.pack(">I", 1) + s(b"\0" * 16) + s(b"\0" * 32) + extra
    return "-----BEGIN OPENSSH PRIVATE KEY-----\n" + "\n".join(b64lines(raw, 70)) + "\n-----END OPENSSH PRIVATE KEY-----\n"


w("bad-ossh-bcrypt-rounds2048", openssh_body("aes256-ctr", "bcrypt", s(b"\0" * 16) + struct.pack(">I", 2048)))
w("bad-ossh-bcrypt-salt4", openssh_body("aes256-ctr", "bcrypt", s(b"\0" * 4) + struct.pack(">I", 16)))
w("bad-ossh-bcrypt-rounds0", openssh_body("aes256-ctr", "bcrypt", s(b"\0" * 16) + struct.pack(">I", 0)))
w("bad-ossh-bcrypt-trailing", openssh_body("aes256-ctr", "bcrypt", s(b"\0" * 16) + struct.pack(">I", 16) + b"x"))
w("bad-ossh-none-with-kdf", openssh_body("none", "bcrypt", s(b"\0" * 16) + struct.pack(">I", 16)))
w("bad-ossh-aaaa", "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----")
w("bad-blank", "   \n\t  ")
w("bad-bom-blank", "﻿  \r\n ")
w("bad-not-a-key", "not a key")
zero48 = base64.b64encode(b"\0" * 48).decode()
craft = """PuTTY-User-Key-File-3: ssh-ed25519
Encryption: aes256-cbc
Comment: ppk-comment
Public-Lines: 1
AAAA
Key-Derivation: Argon2id
Argon2-Memory: {m}
Argon2-Passes: {t}
Argon2-Parallelism: {p}
Argon2-Salt: 00112233445566778899aabbccddeeff
Private-Lines: 1
{body}
Private-MAC: 0000000000000000000000000000000000000000000000000000000000000000"""
w("bad-ppk3-zero-mac", craft.format(m=64, t=2, p=1, body=zero48))
w("bad-ppk3-parallelism16", craft.format(m=64, t=2, p=16, body="A" * 64))
w("bad-ppk3-memory-low", craft.format(m=4, t=2, p=1, body=zero48))
w("bad-proc-missing-dek", "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\n\nQUJDRA==\n-----END RSA PRIVATE KEY-----")
w("bad-proc-iv-length", "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,0011\n\n" + zero48 + "\n-----END RSA PRIVATE KEY-----")
w("bad-proc-cipher", "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CFB,00112233445566778899AABBCCDDEEFF\n\n" + zero48 + "\n-----END RSA PRIVATE KEY-----")
w("bad-proc-garbage-body", "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,00112233445566778899AABBCCDDEEFF\n\n" + zero48 + "\n-----END RSA PRIVATE KEY-----")
w("bad-p8-garbage", "-----BEGIN PRIVATE KEY-----\n" + zero48 + "\n-----END PRIVATE KEY-----")
w("bad-encp8-garbage", "-----BEGIN ENCRYPTED PRIVATE KEY-----\n" + zero48 + "\n-----END ENCRYPTED PRIVATE KEY-----")
w("bad-rsa-garbage", "-----BEGIN RSA PRIVATE KEY-----\n" + zero48 + "\n-----END RSA PRIVATE KEY-----")
w("bad-ppk-garbage", "PuTTY-User-Key-File-2: ssh-rsa\nEncryption: none\nComment: x\nPublic-Lines: 1\nAAAA\nPrivate-Lines: 1\nAAAA\nPrivate-MAC: 00\n")


def read(name):
    with open(os.path.join(OUT, name), encoding="utf-8", newline="") as f:
        return f.read()


ed = read("ossh-ed25519-plain")
w("norm-ed25519-bom-crlf", "﻿ \n" + ed.replace("\n", "\r\n") + "  \r\n\t")
w("norm-ed25519-cr-only", ed.replace("\n", "\r"))
lines = ed.strip().split("\n")
w("bad-ossh-truncated", "\n".join(lines[:3] + lines[-1:]) + "\n")
w("bad-ossh-no-end", "\n".join(lines[:-1]) + "\n")
w("odd-ossh-prefixed-text", "Here is my key:\n" + ed)
w("odd-ossh-suffixed-text", ed + "trailing words\n")
w("bad-public-key-line", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMy1lo7CjNSoWnX+sMU5VckXR4LhG8/uQg2h23X+hNvx test\n")
rsa1 = read("osl-rsa-pkcs1-plain")
w("norm-rsa-pkcs1-indented", "\n".join("   " + l for l in rsa1.strip().split("\n")))

files = sorted(f for f in os.listdir(OUT) if f != "cases.json")
passes = {"ossh-ed25519-unicodepass": "  密码 pass ✓ "}
cases = []
for f in files:
    for p in ("", "wrong-pass", passes.get(f, P)):
        cases.append({"file": f, "passphrase": p, "comment": None})
for f, c in [("ossh-ed25519-plain", "override"), ("ossh-ed25519-plain", ""),
             ("ossh-rsa2048-plain", "ops\u001b[31m-injected\u0007\u0085line2 line3 end\t!"),
             ("p8-rsa2048-plain", "  padded  \n"), ("ppk3-ecdsa256-plain", "x\u001fy\u007fz"),
             ("osl-ed25519-p8-plain", "p8-ed")]:
    cases.append({"file": f, "passphrase": "", "comment": c})
cases.append({"file": "ossh-ed25519-enc", "passphrase": P, "comment": "  "})
comments = ["", "  plain  ", "a\tb", "a\r\nb", "\u0000x\u001f", "x\u007f\u0080\u0085\u009fy", "line sep end",
            " nbsp ", "\u001cfs\u001d", "​zw​", "　ideo　", "emoji 🔑 ok", "\u0085lead"]
with open(os.path.join(OUT, "cases.json"), "w", encoding="utf-8") as f:
    json.dump({"files": files, "cases": cases, "comments": comments}, f, ensure_ascii=False, indent=1)
print(len(files), "files", len(cases), "cases")
