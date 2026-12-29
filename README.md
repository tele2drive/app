# Tele2Drive

Source code: https://github.com/tele2drive/app

Encrypted photo & video backup to a private Telegram channel ("T2D").

## Setup (nothing manual)
- CI fetches API id/hash from https://tele2drive.github.io/api/get at build time (never committed).
- TDLib comes as a prebuilt Maven AAR: `io.github.tdlib-android:core:0.1.7` (see `app/build.gradle.kts`). No source build in CI.
- CI builds the Rust core for four ABIs and produces one universal APK.

## Channel and db.json (v3)
- Private channel "T2D" is created if missing. `db.json` is the first post, pinned, and edited after every file.
- `sha512` = SHA-512(password), hex. Password check.
- `hint` = plain text, shown on the unlock screen before login.
- `meta` = AES-GCM(index of items) keyed with Argon2id(password, salt). Names, sizes and part ids are inside.
- Parts are named randomly; the index in `meta` maps them back to files.

## Backup
- Each item is encrypted straight from its file descriptor into parts of 1.99 GB, uploaded, then the local parts are deleted.
- After the "Remove original files?" popup (checkbox "I agree" required), uploaded originals are removed in batches of 10, each batch confirmed through Android's system delete dialog.

## Known gaps
- Restore is not in the UI yet.
- Not compiled or run. The first CI run is the real test.
- Release APK is signed with the debug key.
