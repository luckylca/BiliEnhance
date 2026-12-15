# BiliEnhance development

This repository is the development home for BiliEnhance. Build from its Gradle wrapper. Keep local device captures, signing files, upstream checkouts and research archives out of Git.

- Preserve the application ID `io.github.luckylca.bilienhance` and the LSPosed scope `tv.danmaku.bili`. Resolve host classes with the target loader. Fail closed on signature mismatches and avoid global hooks.
- Keep third-party requests, scripts and media work in `:catalog`. Never forward Bilibili credentials, account state or private headers. Keep IPC limited to the metadata and controls required by the active route.
- Keep provider, object kind, subject and episode identities distinct. Never map external items to Bilibili identifiers or expose Bilibili write actions for third-party comments or danmaku. Keep third-party favorites and follows local.
- Use authorized media and public APIs. Log only bounded, content-free diagnostics. Never commit credentials, device serials, signed URLs or raw device data.
- Preserve AGPL notices, source provenance and license texts. See `third_party/animeko-source-core/README.md` before updating imported Kotlin code.
- Run `./gradlew :app:testDebugUnitTest :app:assembleDebug` for code changes. Distinguish unit tests from device playback checks. Confirm the device and installed package versions before device work. On OPD2515 use KernelSU Manager's Soft reboot for any required restart.
