# Release signing (deliberately committed — read this)

`release.p12` is the **private signing key** for release APKs, committed to this public
repository **on purpose** (owner's explicit choice, 2026-12-11), so that any build — CI or
local — produces an installable, consistently signed APK with zero secret setup.

Consequence: **anyone can build an APK signed as this app.** If this project ever needs real
update integrity, replace this file with a private key (GitHub repo secrets are already wired:
`SIGNING_KEYSTORE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD` —
the env-based signing config takes priority over the committed one) and rotate
`versionCode` / consider a new `applicationId`.

- Keystore: PKCS12, alias `aospisland`, store/key password `aospisland`
- Env override (secrets): see `app/build.gradle`
