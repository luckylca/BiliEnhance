"""Import the portable Animeko title/search kernel; --check verifies reproducibility.
No upstream app/network/account classes are supplied or replaced by compatibility stubs.
"""
from pathlib import Path
import hashlib, json, subprocess, sys
root = Path(__file__).resolve().parents[1]
up = root / 'research/upstream/animeko'
prefix = 'app/shared/app-data/src/commonMain/kotlin/domain/mediasource/'
inputs = [prefix + n for n in ['StringMatcher.kt', 'MediaListFilters.kt', 'MediaSourceEngineHelpers.kt']]
inputs += ['utils/platform/src/commonMain/kotlin/Strings.kt', prefix + 'KeywordSearchChain.kt']
inputs += ['datasource/api/src/commonMain/kotlin/EpisodeSort.kt', 'datasource/api/src/commonMain/kotlin/EpisodeType.kt', prefix + 'web/format/SelectorChannelFormat.kt', prefix + 'web/WebSearchSubjectInfo.kt']
inputs += ['app/shared/app-data/src/commonMain/kotlin/domain/media/fetch/FallbackSearchKeywords.kt']
commit = subprocess.check_output(['git', '-C', str(up), 'rev-parse', 'HEAD'], text=True).strip()
if commit != '5bc9006ba4aea2b4ebc9e25899755bc51153fdc0':
    raise SystemExit('unexpected upstream revision: ' + commit)
sources = {n: (up / n).read_text(encoding='utf-8') for n in inputs}
base = root / 'app/src/main/kotlin/me/him188/ani'
outputs = {}
outputs[base / 'app/domain/mediasource/StringMatcher.kt'] = sources[inputs[0]]
s = sources[inputs[1]]
s = s.replace('import me.him188.ani.datasources.api.EpisodeSort\n', '').replace('import me.him188.ani.datasources.api.topic.contains\n', '')
start = s.index('    /**', s.index('object MediaListFilters {'))
end = s.index('    private val numberMappings', start)
s = s[:start] + '    // Adapter: model filters omitted; IntSet storage uses Kotlin Set<Int>.\n\n' + s[end:]
s = s.replace('import androidx.collection.IntSet\n', '').replace('import androidx.collection.MutableIntSet\n', '')
s = s.replace('IntSet {', 'Set<Int> {')
s = s.replace('return MutableIntSet(chars.size).apply {\n        chars.forEach { add(it.code) }\n    }', 'return chars.map { it.code }.toSet()')
outputs[base / 'app/domain/mediasource/MediaListFilters.kt'] = s
s = sources[inputs[2]]
start = s.index('import io.ktor.http.URLBuilder')
end = s.index('    fun getSearchKeyword(')
s = s[:start] + 'object MediaSourceEngineHelpers {\n' + s[end:]
outputs[base / 'app/domain/mediasource/MediaSourceEngineHelpers.kt'] = s
outputs[base / 'utils/platform/Strings.kt'] = sources[inputs[3]].replace('import androidx.collection.IntSet\n', '').replace('chars: IntSet', 'chars: Set<Int>')
# The upstream ordering block is unchanged. Flow/Media/telemetry are replaced by
# a blocking generic callback; the existing adapters own cancellation, HTTP pacing and emission.
s = sources[inputs[4]]
license_header = s[:s.index('package ')]
ordering = s[s.index('            val primarySet ='):s.index('            totalSizeState.value =')]
outputs[base / 'app/domain/mediasource/BlockingKeywordSearchChain.kt'] = license_header + 'package me.him188.ani.app.domain.mediasource\n\nimport java.io.IOException\nimport java.util.function.Predicate\n\n/** Boundary adapter for KeywordSearchChain.kt: generic results and blocking I/O.\n * HTTP pacing, cancellation and streaming candidate callbacks live in the host adapter.\n * The ordering block below is imported verbatim, not independently reimplemented.\n */\nobject BlockingKeywordSearchChain {\n    fun interface Search<T> {\n        @Throws(IOException::class)\n        fun search(keyword: String): List<T>\n    }\n    @Throws(IOException::class)\n    fun <T> run(primary: List<String>, fallback: List<String>, remembered: List<String>,\n                matches: Predicate<List<T>>, search: Search<T>): List<T> {\n            var matched = false\n            val results = mutableListOf<T>()\n            fun searchAndEmit(name: String) {\n                val media = search.search(name)\n                if (!matched && matches.test(media)) matched = true\n                results.addAll(media)\n            }\n' + ordering.replace('suspend fun searchInOrder', 'fun searchInOrder') + '            return results\n    }\n}\n'
# Portable episode value/parser: serialization annotations and unused BigNum overloads
# are omitted. String parsing, comparison, movie conversion and whole-work labels are upstream.
import re
s = sources[inputs[5]]
s = re.sub(r'^import (?:kotlinx.serialization.*|me.him188.ani.datasources.api.topic.EpisodeRange|me.him188.ani.utils.serialization.BigNum)\n', '', s, flags=re.M)
s = re.sub(r'@(?:Serializable|ProtoNumber\(\d+\)|SerialName\("[^" ]+"\)) ?', '', s)
a = s.index('fun EpisodeSort(int: Int,')
b = s.index('fun EpisodeSort(int: BigNum,')
s = s[:a] + s[b:].replace('int: BigNum', 'int: Int').replace('int.isNegative()', 'int < 0')
outputs[base / 'datasources/api/EpisodeSort.kt'] = s
s = sources[inputs[6]].replace('import kotlinx.serialization.Serializable\n','').replace('@Serializable\n','')
outputs[base / 'datasources/api/EpisodeType.kt'] = s
s = sources[inputs[7]]
a = s.index('        private fun isPossiblyMovie(')
b = s.index('\n    }\n}', a)
functions = s[a:b]
s = sources[inputs[8]]
a = s.index('private fun isWholeWorkLabel(')
whole_work = s[a:]
outputs[base / 'app/domain/mediasource/UpstreamEpisodeParsing.kt'] = license_header + 'package me.him188.ani.app.domain.mediasource\n\nimport me.him188.ani.datasources.api.EpisodeSort\n\n/** Source parser boundary. Unknown labels stay unknown; row position is not an episode ID. */\nobject UpstreamEpisodeParsing {\n    fun parse(name: String, raw: String?): EpisodeSort {\n        val parsed = convertSpecialEpisodes(name, raw)\n        return if (parsed is EpisodeSort.Unknown && isWholeWorkLabel(name)) EpisodeSort("1") else parsed\n    }\n    fun number(name: String, raw: String?): Double = parse(name, raw).number?.toDouble() ?: 0.0\n' + functions + '\n}\n\n' + whole_work
s = sources[inputs[9]]
s = s.replace('import me.him188.ani.app.data.models.subject.SubjectSeriesInfo\n', '').replace('import me.him188.ani.datasources.api.source.MediaFetchRequest\n', '')
s = s.replace('internal fun computeFallbackSearchKeywords', 'fun computeFallbackSearchKeywords')
outputs[base / 'app/domain/media/fetch/FallbackSearchKeywords.kt'] = s
manifest = {'upstream': 'https://github.com/open-ani/animeko', 'revision': commit,
            'license': 'AGPL-3.0-only', 'inputs': {n: hashlib.sha256((up/n).read_bytes()).hexdigest() for n in inputs},
            'outputs': {str(p.relative_to(root)).replace('\\','/'): hashlib.sha256(s.encode()).hexdigest() for p,s in outputs.items()}}
outputs[root / 'third_party/animeko-source-core/provenance.json'] = json.dumps(manifest, indent=2, ensure_ascii=False) + '\n'
outputs[root / 'third_party/animeko-source-core/LICENSE'] = (up/'LICENSE.txt').read_text(encoding='utf-8')
for path, text in outputs.items():
    data=text.encode('utf-8')
    if '--check' in sys.argv:
        if not path.exists() or path.read_bytes()!=data: raise SystemExit('import differs: '+str(path))
    else:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
print(('Verified' if '--check' in sys.argv else 'Imported') + ' Animeko title kernel: '+commit)
