#!/usr/bin/env bash
# Non-ASCII passphrase samples made with the standard tools; run inside the corpus directory.
set -euo pipefail
U='pässwörd 密码 ✓'
k() { ssh-keygen -q -t "$2" ${3:+-b $3} -N "$U" -C "" "${@:4}" -f "$1" </dev/null >/dev/null; rm -f "$1.pub"; }
k uni-p8-ecdsa256-pbes2 ecdsa 256 -m PKCS8
k uni-pem-rsa2048-aes128 rsa 2048 -m PEM
k uni-ossh-ed25519 ed25519 "" -a 16
openssl genpkey -algorithm rsa -pkeyopt rsa_keygen_bits:2048 -out /tmp/uni-src.pem 2>/dev/null
openssl pkcs8 -topk8 -in /tmp/uni-src.pem -passout "pass:$U" -v1 PBE-SHA1-3DES -out uni-osl-p8-pbes1-sha1-3des
openssl pkcs8 -topk8 -in /tmp/uni-src.pem -passout "pass:$U" -v1 PBE-MD5-DES -provider legacy -provider default -out uni-osl-p8-pbes1-md5-des
openssl rsa -in /tmp/uni-src.pem -traditional -des3 -passout "pass:$U" -out uni-osl-pkcs1-des3 2>/dev/null
rm -f /tmp/uni-src.pem
