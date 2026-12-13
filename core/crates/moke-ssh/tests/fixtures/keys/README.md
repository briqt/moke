# Key corpus

Throwaway keys only. `golden.json` records, for each file in `corpus/` and each passphrase,
what the JVM key implementation of commit `b3f73a8` returned: public key line, fingerprint,
algorithm label, comment, comment-fallback line or error, plus encryption detection, kind
label and comment cleaning. The Rust tests (`tests/keys_golden.rs`) and the app unit tests
(`SshKeysGoldenTest`) compare against it; intentional differences are listed in both tests.

Regenerating produces new random keys, so the golden file must be re-recorded with it:

1. `bash gen/gen.sh corpus` (OpenSSH 9.6 `ssh-keygen`, OpenSSL 3.0 with the legacy provider)
2. `python3 gen/gen_extra.py corpus` (needs `cryptography` with Argon2id, for PPK files)
3. `python3 gen/gen_sk.py corpus`
4. `cd corpus && bash ../gen/gen_review.sh && python3 ../gen/gen_review_ppk.py .` (non-ASCII
   passphrases), then append their cases
   (`""`, `wrong-pass`, the real passphrase `pässwörd 密码 ✓`) to `corpus/cases.json`.
5. Copy `gen/SshKeysGoldenFreeze.kt` into the app unit tests of the commit to record, run it
   alone, and convert `app/build/keys-golden-raw.json` to `golden.json` (same fields, keys in
   the order shown there). Remove `corpus/cases.json` afterwards.

`python3 gen/gen_review.py corpus` writes the `dos-*` inputs, which are not part of the golden
file: they must be rejected quickly and are checked by their own tests.
