# Animeko HLS attribution

The following Java files are adaptations of OpenAni/Animeko code at commit
`5bc9006ba4aea2b4ebc9e25899755bc51153fdc0` from
<https://github.com/open-ani/animeko>:

- `app/src/main/java/io/github/luckylca/bilienhance/data/media/hls/HlsPtsContinuity.java`
  derives from `app/shared/app-data/src/commonMain/kotlin/domain/media/hls/HlsPtsContinuity.kt`.
- `app/src/main/java/io/github/luckylca/bilienhance/data/media/hls/TsVideoPts.java`
  derives from the read-only `TsPacketReader` in `TsTimestampRewriter.kt` in that directory.
- `app/src/main/java/io/github/luckylca/bilienhance/data/media/hls/HlsAdFilter.java`
  adapts the conservative removal policy in `HlsManifestFilter.kt`, with a separate bounded line parser.

Copyright (C) 2024-2026 OpenAni and contributors. These adaptations are licensed under the
GNU Affero General Public License, version 3. The unmodified license text is in [COPYING](COPYING).

Changes: Java interfaces and types, Android-independent filtering, stricter damaged-packet checks,
bounded VOD layout handling, and integration with Media3's native playlist parser and direct transport.
This integration does not use Animeko's segment proxy or rewrite TS timestamps.

BiliEnhance distributes these adaptations under AGPL-3.0-only. The corresponding source
is available at <https://github.com/luckylca/BiliEnhance>. See also the
[search core attribution](../animeko-source-core/README.md).
