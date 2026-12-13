#!/usr/bin/env bash
# Generates the throwaway key corpus with the standard tools into $1 (step 1 of 3).
set -euo pipefail
OUT="$1"
rm -rf "$OUT"; mkdir -p "$OUT"; cd "$OUT"
P=pw-test
k() { # name type bits passphrase comment [extra...]
  local name=$1 type=$2 bits=$3 pass=$4 comment=$5; shift 5
  local b=(); [ -n "$bits" ] && b=(-b "$bits")
  ssh-keygen -q -t "$type" "${b[@]}" -N "$pass" -C "$comment" "$@" -f "$name" </dev/null >/dev/null
  rm -f "$name.pub"
}
# openssh-key-v1
k ossh-ed25519-plain ed25519 "" "" "ed-plain@test"
k ossh-ed25519-enc ed25519 "" "$P" "ed-enc@test" -a 16
k ossh-rsa1024-plain rsa 1024 "" "rsa1024"
k ossh-rsa2048-plain rsa 2048 "" "rsa-plain"
k ossh-rsa2048-enc rsa 2048 "$P" "rsa-enc" -a 16
k ossh-rsa3072-enc rsa 3072 "$P" "" -a 16
k ossh-ecdsa256-plain ecdsa 256 "" "ec256"
k ossh-ecdsa256-enc ecdsa 256 "$P" "ec256-enc" -a 16
k ossh-ecdsa384-plain ecdsa 384 "" "ec384"
k ossh-ecdsa384-enc ecdsa 384 "$P" "ec384-enc" -a 16
k ossh-ecdsa521-plain ecdsa 521 "" "ec521"
k ossh-ecdsa521-enc ecdsa 521 "$P" "ec521-enc" -a 16
k ossh-dsa-plain dsa "" "" "dsa-plain" || echo "dsa unavailable"
k ossh-dsa-enc dsa "" "$P" "dsa-enc" -a 16 || echo "dsa unavailable"
for c in aes128-ctr aes192-ctr aes128-cbc aes192-cbc aes256-cbc aes128-gcm@openssh.com aes256-gcm@openssh.com chacha20-poly1305@openssh.com 3des-cbc; do
  n=${c%@openssh.com}
  k "ossh-ed25519-z-$n" ed25519 "" "$P" "cipher $c" -a 16 -Z "$c" || echo "cipher $c unavailable"
done
k ossh-rsa2048-z-aes256-gcm rsa 2048 "$P" "rsa gcm" -a 16 -Z aes256-gcm@openssh.com
k ossh-ed25519-rounds100 ed25519 "" "$P" "rounds100" -a 100
k ossh-ed25519-rounds1025 ed25519 "" "$P" "rounds1025" -a 1025
k ossh-ed25519-unicode ed25519 "" "" "ключ 测试 ✓ émoji 🔑"
k ossh-ed25519-tab ed25519 "" "" $'tab\there  spaced\x7fdel'
k ossh-ed25519-nocomment ed25519 "" "" ""
k ossh-ed25519-unicodepass ed25519 "" "  密码 pass ✓ " "unicode-pass" -a 16
# PEM (traditional)
k pem-rsa2048-plain rsa 2048 "" "x" -m PEM
k pem-rsa2048-enc rsa 2048 "$P" "x" -m PEM
k pem-ecdsa256-plain ecdsa 256 "" "x" -m PEM
k pem-ecdsa256-enc ecdsa 256 "$P" "x" -m PEM
k pem-ecdsa384-enc ecdsa 384 "$P" "x" -m PEM
k pem-ecdsa521-plain ecdsa 521 "" "x" -m PEM
k pem-dsa-plain dsa "" "" "x" -m PEM || true
k pem-dsa-enc dsa "" "$P" "x" -m PEM || true
# PKCS#8
k p8-rsa2048-plain rsa 2048 "" "x" -m PKCS8
k p8-rsa2048-enc rsa 2048 "$P" "x" -m PKCS8
k p8-ecdsa384-plain ecdsa 384 "" "x" -m PKCS8
k p8-ecdsa256-enc ecdsa 256 "$P" "x" -m PKCS8
k p8-dsa-enc dsa "" "$P" "x" -m PKCS8 || true

o() { openssl "$@" 2>/dev/null; }
o genpkey -algorithm ed25519 -out osl-ed25519-p8-plain
o pkcs8 -topk8 -in osl-ed25519-p8-plain -passout pass:$P -out osl-ed25519-p8-pbes2-aes256
o pkcs8 -topk8 -in osl-ed25519-p8-plain -passout pass:$P -v2 des3 -out osl-ed25519-p8-pbes2-des3
o pkcs8 -topk8 -in osl-ed25519-p8-plain -passout pass:$P -v2 aes-128-cbc -v2prf hmacWithSHA1 -out osl-ed25519-p8-pbes2-aes128-sha1
o pkcs8 -topk8 -in osl-ed25519-p8-plain -passout pass:$P -v2 aes-192-cbc -v2prf hmacWithSHA512 -out osl-ed25519-p8-pbes2-aes192-sha512
o pkcs8 -topk8 -in osl-ed25519-p8-plain -passout pass:$P -scrypt -scrypt_N 1024 -scrypt_r 8 -scrypt_p 1 -out osl-ed25519-p8-scrypt || true
o genpkey -algorithm rsa -pkeyopt rsa_keygen_bits:2048 -out osl-rsa-p8-plain
o pkcs8 -topk8 -in osl-rsa-p8-plain -passout pass:$P -v1 PBE-SHA1-3DES -out osl-rsa-p8-pbes1-sha1-3des
o pkcs8 -topk8 -in osl-rsa-p8-plain -passout pass:$P -v1 PBE-SHA1-2DES -out osl-rsa-p8-pbes1-sha1-2des || true
o pkcs8 -topk8 -in osl-rsa-p8-plain -passout pass:$P -v1 PBE-MD5-DES -provider legacy -provider default -out osl-rsa-p8-pbes1-md5-des || true
o pkcs8 -topk8 -in osl-rsa-p8-plain -passout pass:$P -v1 PBE-SHA1-DES -provider legacy -provider default -out osl-rsa-p8-pbes1-sha1-des || true
o pkcs8 -topk8 -in osl-rsa-p8-plain -passout pass:$P -v1 PBE-SHA1-RC2-128 -provider legacy -provider default -out osl-rsa-p8-pbes1-sha1-rc2-128 || true
o pkcs8 -topk8 -in osl-rsa-p8-plain -passout pass:$P -v1 PBE-SHA1-RC4-128 -provider legacy -provider default -out osl-rsa-p8-pbes1-sha1-rc4-128 || true
o pkcs8 -topk8 -in osl-rsa-p8-plain -passout pass:$P -v2 des -provider legacy -provider default -out osl-rsa-p8-pbes2-des || true
o rsa -in osl-rsa-p8-plain -traditional -out osl-rsa-pkcs1-plain
o rsa -in osl-rsa-p8-plain -traditional -aes256 -passout pass:$P -out osl-rsa-pkcs1-aes256
o rsa -in osl-rsa-p8-plain -traditional -aes192 -passout pass:$P -out osl-rsa-pkcs1-aes192
o rsa -in osl-rsa-p8-plain -traditional -des3 -passout pass:$P -out osl-rsa-pkcs1-des3
o rsa -in osl-rsa-p8-plain -traditional -des -passout pass:$P -provider legacy -provider default -out osl-rsa-pkcs1-des || true
o ecparam -name prime256v1 -genkey -out osl-ec256-params-plain
o ecparam -name secp384r1 -genkey -noout -out osl-ec384-sec1-plain
o ec -in osl-ec384-sec1-plain -aes256 -passout pass:$P -out osl-ec384-sec1-aes256
o ec -in osl-ec256-params-plain -des3 -passout pass:$P -out osl-ec256-sec1-des3
o ec -in osl-ec256-params-plain -conv_form compressed -out osl-ec256-compressed-plain || true
o ecparam -name secp256k1 -genkey -noout -out osl-ec-k256-plain
o pkcs8 -topk8 -nocrypt -in osl-ec-k256-plain -out osl-ec-k256-p8-plain
o genpkey -algorithm ed448 -out osl-ed448-p8-plain || true
for f in *; do [ -s "$f" ] || rm -f "$f"; done
ls | wc -l
