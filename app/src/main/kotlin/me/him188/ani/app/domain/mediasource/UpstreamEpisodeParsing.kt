/*
 * Copyright (C) 2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.mediasource

import me.him188.ani.datasources.api.EpisodeSort

/** Source parser boundary. Unknown labels stay unknown; row position is not an episode ID. */
object UpstreamEpisodeParsing {
    fun parse(name: String, raw: String?): EpisodeSort {
        val parsed = convertSpecialEpisodes(name, raw)
        return if (parsed is EpisodeSort.Unknown && isWholeWorkLabel(name)) EpisodeSort("1") else parsed
    }
    fun number(name: String, raw: String?): Double = parse(name, raw).number?.toDouble() ?: 0.0
        private fun isPossiblyMovie(title: String): Boolean {
            // https://github.com/open-ani/animeko/pull/1171#issuecomment-2466115293
            if (title == "正片" || title == "高清版") return true

            return "2160P" in title || "1440P" in title || "2K" in title || "4K" in title || "1080P" in title || "720P" in title
        }

        fun convertSpecialEpisodes(name: String, raw: String?): EpisodeSort {
            val rawEp = raw?.let { EpisodeSort(it) }
                ?: EpisodeSort(name)
            return if ((rawEp !is EpisodeSort.Normal) && isPossiblyMovie(name)) {
                EpisodeSort(1) // 电影总是 01
            } else {
                rawEp
            }
        }
}

private fun isWholeWorkLabel(name: String): Boolean {
    if (name.isBlank()) return false
    return name.replace(WHOLE_WORK_LABEL_TOKENS, "")
        .none { it !in WHOLE_WORK_LABEL_SEPARATORS }
}

private val WHOLE_WORK_LABEL_TOKENS = Regex(
    "HD|BD|TC|HC|4K|2K|2160P|1440P|1080P|720P|" +
        "超清|高清|清晰|流畅|标准|抢先|正片|全片|" +
        "原声|原版|国语|日语|粤语|普通话|中字|中文|双语|字幕|版",
    RegexOption.IGNORE_CASE,
)

/** 分隔符与装饰字符, 判定时忽略 */
private const val WHOLE_WORK_LABEL_SEPARATORS = " \t·・-—_/|＋+（）()【】[]"
