"""Crafted inputs whose KDF parameters must be rejected before any derivation runs."""
import base64, os, struct, sys

OUT = sys.argv[1]


def s(b):
    b = b.encode() if isinstance(b, str) else b
    return struct.pack(">I", len(b)) + b


def b64(raw, width):
    t = base64.b64encode(raw).decode()
    return [t[i:i + width] for i in range(0, len(t), width)]


# A: the first block (BEGIN line with two spaces) asks for 8192 bcrypt rounds; a well-formed
# encrypted key follows, which is what a check of the first exact marker would see.
heavy = (b"openssh-key-v1\0" + s("aes256-ctr") + s("bcrypt") + s(s(b"\0" * 16) + struct.pack(">I", 8192))
         + struct.pack(">I", 1) + s(s("ssh-ed25519") + s(b"\1" * 32)) + s(b"\0" * 160))
with open(os.path.join(OUT, "ossh-ed25519-enc"), encoding="utf-8") as f:
    normal = f.read()
text = ("-----BEGIN  OPENSSH PRIVATE KEY-----\n" + "\n".join(b64(heavy, 70))
        + "\n-----END OPENSSH PRIVATE KEY-----\n" + normal)
open(os.path.join(OUT, "dos-ossh-shadowed-rounds"), "w").write(text)

# B: a v3 PPK asking for 512 MiB of Argon2 memory whose comment embeds a harmless OpenSSH block.
none_block = b"openssh-key-v1\0" + s("none") + s("none") + s(b"") + struct.pack(">I", 1) + s(b"") + s(b"")
pub = s("ssh-ed25519") + s(b"\2" * 32)
lines = ["PuTTY-User-Key-File-3: ssh-ed25519", "Encryption: aes256-cbc",
         "Comment: -----BEGIN OPENSSH PRIVATE KEY-----" + base64.b64encode(none_block).decode()
         + "-----END OPENSSH PRIVATE KEY-----",
         "Public-Lines: 1", base64.b64encode(pub).decode(), "Key-Derivation: Argon2id",
         "Argon2-Memory: 524288", "Argon2-Passes: 1", "Argon2-Parallelism: 1",
         "Argon2-Salt: 00112233445566778899aabbccddeeff", "Private-Lines: 1",
         base64.b64encode(b"\0" * 48).decode(), "Private-MAC: " + "0" * 64]
open(os.path.join(OUT, "dos-ppk-argon2-behind-openssh-comment"), "w").write("\n".join(lines) + "\n")

# C: plaintext PKCS #8 DSA key with a 16384-bit p (deriving y would be slow).
def der_len(n):
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(b)]) + b


def tlv(tag, body):
    return bytes([tag]) + der_len(len(body)) + body


def integer(v):
    b = v.to_bytes(v.bit_length() // 8 + 1, "big")
    return tlv(0x02, b)


p = (1 << 16383) | 1
q = (1 << 159) | 1
g = 2
x = (1 << 158) | 12345
alg = tlv(0x30, tlv(0x06, bytes([0x2a, 0x86, 0x48, 0xce, 0x38, 0x04, 0x01])) + tlv(0x30, integer(p) + integer(q) + integer(g)))
pki = tlv(0x30, integer(0) + alg + tlv(0x04, integer(x)))
open(os.path.join(OUT, "dos-p8-dsa-p16384"), "w").write(
    "-----BEGIN PRIVATE KEY-----\n" + "\n".join(b64(pki, 64)) + "\n-----END PRIVATE KEY-----\n")
