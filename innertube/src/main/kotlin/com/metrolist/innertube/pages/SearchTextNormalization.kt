package com.metrolist.innertube.pages

/**
 * 搜索关键词与结果标题的通用归一化及匹配评分工具：
 * 统一大小写、剔除空白与常见分隔标点，并将常用繁体字折叠为简体字，避免繁简、标点或空格差异导致搜不到目标歌曲。
 */
object SearchTextNormalization {
    private val IGNORED_PUNCTUATION_REGEX = Regex("""[\s\-_·•・'"`~!@#$%^&*()（）\[\]【】{}.,，。!！?？:：;；/\\|+]+""")
    private val TOKEN_SPLIT_REGEX = Regex("""[\s\-_·•・,/|]+""")

    private val TRADITIONAL_TO_SIMPLIFIED: Map<Char, Char> =
        mapOf(
            '愛' to '爱', '暗' to '暗', '別' to '别', '車' to '车', '陳' to '陈', '錯' to '错', '單' to '单',
            '島' to '岛', '燈' to '灯', '點' to '点', '東' to '东', '讀' to '读', '獨' to '独', '對' to '对',
            '發' to '发', '飛' to '飞', '風' to '风', '鳳' to '凤', '給' to '给', '個' to '个', '擱' to '搁',
            '廣' to '广', '國' to '国', '過' to '过', '還' to '还', '後' to '后', '華' to '华', '畫' to '画',
            '會' to '会', '記' to '记', '間' to '间', '見' to '见', '傑' to '杰', '盡' to '尽', '經' to '经',
            '鏡' to '镜', '舊' to '旧', '開' to '开', '來' to '来', '藍' to '蓝', '樂' to '乐', '淚' to '泪',
            '離' to '离', '裡' to '里', '龍' to '龙', '倫' to '伦', '馬' to '马', '門' to '门', '夢' to '梦',
            '無' to '无', '鳥' to '鸟', '淺' to '浅', '親' to '亲', '請' to '请', '讓' to '让', '熱' to '热',
            '傷' to '伤', '聲' to '声', '時' to '时', '書' to '书', '雙' to '双', '說' to '说', '歲' to '岁',
            '聽' to '听', '調' to '调', '鐵' to '铁', '銅' to '铜', '團' to '团', '萬' to '万', '為' to '为',
            '溫' to '温', '問' to '问', '寫' to '写', '謝' to '谢', '響' to '响', '線' to '线', '學' to '学',
            '陽' to '阳', '葉' to '叶', '陰' to '阴', '銀' to '银', '與' to '与', '語' to '语', '遠' to '远',
            '願' to '愿', '雲' to '云', '韻' to '韵', '張' to '张', '這' to '这', '鐘' to '钟', '種' to '种',
            '節' to '节', '題' to '题', '詩' to '诗', '紅' to '红', '綠' to '绿', '黃' to '黄', '輯' to '辑',
            '嶼' to '屿', '體' to '体', '驗' to '验', '慶' to '庆', '歡' to '欢', '歌' to '歌', '曲' to '曲',
            '純' to '纯', '伴' to '伴', '奏' to '奏', '現' to '现', '場' to '场', '版' to '版', '實' to '实',
            '錄' to '录', '音' to '音', '頻' to '频', '鋼' to '钢', '結' to '结', '他' to '他', '妳' to '你',
            '邊' to '边', '變' to '变', '當' to '当', '電' to '电', '動' to '动', '斷' to '断', '總' to '总',
            '處' to '处', '氣' to '气', '應' to '应', '該' to '该', '迎' to '迎', '難' to '难', '誰' to '谁',
            '幾' to '几', '裡' to '里', '樣' to '样', '麼' to '么', '嗎' to '吗', '吧' to '吧', '啦' to '啦',
        )

    fun normalize(input: String): String {
        if (input.isBlank()) return ""
        val cleaned = input.lowercase().replace(IGNORED_PUNCTUATION_REGEX, "")
        if (cleaned.isEmpty()) return ""
        val sb = StringBuilder(cleaned.length)
        for (ch in cleaned) {
            sb.append(TRADITIONAL_TO_SIMPLIFIED[ch] ?: ch)
        }
        return sb.toString()
    }

    /**
     * 为候选条目计算与查询词的相关性得分（越高越贴近目标歌曲）。
     * 支持“歌名 歌手”混合检索与繁简等价对比。
     */
    fun scoreSongMatch(
        query: String,
        title: String,
        artistNames: List<String>,
    ): Int {
        val normQuery = normalize(query)
        if (normQuery.isEmpty()) return 0

        val normTitle = normalize(title)
        val normArtists = artistNames.map(::normalize).filter { it.isNotEmpty() }
        val combined = buildString {
            append(normTitle)
            normArtists.forEach { append(it) }
        }

        var score = 0
        when {
            normTitle == normQuery -> score += 1_200
            normTitle.startsWith(normQuery) -> score += 800
            normTitle.contains(normQuery) -> score += 450
            combined.contains(normQuery) -> score += 320
        }

        val tokens =
            query
                .trim()
                .split(TOKEN_SPLIT_REGEX)
                .map(::normalize)
                .filter { it.isNotEmpty() }

        if (tokens.size > 1) {
            var titleHits = 0
            var artistHits = 0
            tokens.forEach { token ->
                if (normTitle.contains(token)) {
                    titleHits++
                } else if (normArtists.any { it.contains(token) }) {
                    artistHits++
                }
            }
            if (titleHits + artistHits == tokens.size) {
                score += 650 + titleHits * 60 + artistHits * 40
            } else {
                score += titleHits * 110 + artistHits * 70
            }
        } else if (normArtists.any { it.contains(normQuery) }) {
            score += 180
        }

        return score
    }
}
