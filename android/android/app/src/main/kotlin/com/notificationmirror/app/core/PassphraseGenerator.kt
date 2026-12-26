package com.notificationmirror.app.core

/** Random word passphrases, 5 words joined with "-" (Req 2.7, 2.8, 2.14). */
class PassphraseGenerator(private val words: List<String>, private val random: SecureRandomSource) {
    init {
        checkWordList(words)
    }

    fun generate(wordCount: Int = DEFAULT_WORDS): String {
        require(wordCount >= DEFAULT_WORDS) { "at least $DEFAULT_WORDS words" }
        return (1..wordCount).joinToString("-") { words[random.nextInt(words.size)] }
    }

    companion object {
        const val DEFAULT_WORDS = 5
        const val MIN_WORDS_IN_LIST = 7_776
        private const val WORD_RESOURCE = "eff_large_wordlist.txt"

        /** The bundled EFF large list, checked at load time. */
        val BUNDLED_WORDS: List<String> by lazy { loadResourceLines(WORD_RESOURCE).also(::checkWordList) }

        fun checkWordList(words: List<String>) {
            require(words.size >= MIN_WORDS_IN_LIST) { "word list has ${words.size} entries, needs $MIN_WORDS_IN_LIST" }
            require(words.toSet().size == words.size) { "word list has duplicate entries" }
            require(words.none { '-' in it || it.isBlank() }) { "word list entries must be non-blank and contain no '-'" }
        }
    }
}
