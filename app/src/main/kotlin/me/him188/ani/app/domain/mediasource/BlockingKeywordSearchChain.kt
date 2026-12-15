/*
 * Copyright (C) 2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.mediasource

import java.io.IOException
import java.util.function.Predicate

/** Boundary adapter for KeywordSearchChain.kt: generic results and blocking I/O.
 * HTTP pacing, cancellation and streaming candidate callbacks live in the host adapter.
 * The ordering block below is imported verbatim, not independently reimplemented.
 */
object BlockingKeywordSearchChain {
    fun interface Search<T> {
        @Throws(IOException::class)
        fun search(keyword: String): List<T>
    }
    @Throws(IOException::class)
    fun <T> run(primary: List<String>, fallback: List<String>, remembered: List<String>,
                matches: Predicate<List<T>>, search: Search<T>): List<T> {
            var matched = false
            val results = mutableListOf<T>()
            fun searchAndEmit(name: String) {
                val media = search.search(name)
                if (!matched && matches.test(media)) matched = true
                results.addAll(media)
            }
            val primarySet = primary.toHashSet()
            val rememberedSet = remembered.toHashSet()
            fun searchInOrder(names: List<String>) {
                for (name in names) {
                    // 主关键词全搜, 回退关键词搜到为止
                    if (matched && name !in primarySet) break
                    searchAndEmit(name)
                }
            }
            searchInOrder(remembered)
            if (!matched) searchInOrder((primary + fallback).filter { it !in rememberedSet })
            return results
    }
}
