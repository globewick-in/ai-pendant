package com.local.aipendant.ai

/**
 * Fast, offline Devanagari -> natural Roman Hinglish transliterator (zero model, 0 ms).
 *
 * Preserves English words untouched ("mobile", "application", "beta test") while converting
 * Hindi Devanagari words into readable English A-Z letters with Hindi schwa-deletion rules:
 *   "हटाना पड़ेगा, वरना तो mobile भर जाएगा" -> "hatana padega, warna to mobile bhar jaega"
 */
object HinglishTransliterator {

    private val INDEPENDENT_VOWELS = mapOf(
        'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee",
        'उ' to "u", 'ऊ' to "oo", 'ऋ' to "ri",
        'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au",
        'ऑ' to "o", 'ऍ' to "e"
    )

    private val MATRAS = mapOf(
        'ा' to "a", 'ि' to "i", 'ी' to "i",
        'ु' to "u", 'ू' to "u", 'ृ' to "ri",
        'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au",
        'ॉ' to "o", 'ॅ' to "e"
    )

    private val CONSONANTS = mapOf(
        'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
        'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
        'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
        'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
        'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
        'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
        'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
        'ळ' to "l",
        // Nukta consonants (single code points)
        '\u0958' to "q", '\u0959' to "kh", '\u095A' to "gh", '\u095B' to "z",
        '\u095C' to "d", '\u095D' to "dh", '\u095E' to "f", '\u095F' to "y"
    )

    // Pre-composed nukta substitutions for base + \u093C
    private val NUKTA_MAP = mapOf(
        'क' to "q", 'ख' to "kh", 'ग' to "gh", 'ज' to "z",
        'ड' to "d", 'ढ' to "dh", 'फ' to "f", 'य' to "y"
    )

    private val HALANT = '्'
    private val NUKTA = '\u093C'
    private val ANUSVARA = 'ं'
    private val CHANDRABINDU = 'ँ'
    private val VISARGA = 'ः'

    fun toHinglish(input: String): String {
        if (input.isEmpty()) return input
        // Fast path: no Devanagari characters present
        if (input.none { it in '\u0900'..'\u097F' }) return input

        // Process token by token so English words and punctuation stay intact
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch in '\u0900'..'\u097F') {
                val start = i
                while (i < input.length && input[i] in '\u0900'..'\u097F') i++
                val word = input.substring(start, i)
                sb.append(transliterateWord(word))
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun transliterateWord(word: String): String {
        // Parse into syllables: (romanConsonant/vowel, hasInherentA, explicitVowel, nasal)
        data class Unit(
            val text: String,
            val isConsonant: Boolean,
            val hasSchwa: Boolean,
            val hasLongOrMatra: Boolean,
            val suffix: String = ""
        )

        val units = mutableListOf<Unit>()
        var i = 0
        while (i < word.length) {
            val ch = word[i]
            when {
                ch == '।' || ch == '॥' -> {
                    units.add(Unit(".", false, false, false))
                    i++
                }
                ch in INDEPENDENT_VOWELS -> {
                    var v = INDEPENDENT_VOWELS[ch]!!
                    var suf = ""
                    if (i + 1 < word.length && (word[i + 1] == ANUSVARA || word[i + 1] == CHANDRABINDU)) {
                        suf = "n"
                        i++
                    }
                    units.add(Unit(v, false, false, true, suf))
                    i++
                }
                ch in CONSONANTS -> {
                    var base = CONSONANTS[ch]!!
                    if (i + 1 < word.length && word[i + 1] == NUKTA) {
                        base = NUKTA_MAP[ch] ?: base
                        i++
                    }
                    var vowel = ""
                    var hasSchwa = true
                    var hasMatra = false
                    var suf = ""

                    if (i + 1 < word.length) {
                        val next = word[i + 1]
                        if (next == HALANT) {
                            hasSchwa = false
                            i++
                        } else if (next in MATRAS) {
                            vowel = MATRAS[next]!!
                            hasSchwa = false
                            hasMatra = true
                            i++
                        }
                    }
                    if (i + 1 < word.length && (word[i + 1] == ANUSVARA || word[i + 1] == CHANDRABINDU)) {
                        val afterNasal = if (i + 2 < word.length) word[i + 2] else null
                        suf = if (afterNasal != null && afterNasal in "पफबभम") "m" else "n"
                        i++
                    } else if (i + 1 < word.length && word[i + 1] == VISARGA) {
                        suf = "h"
                        i++
                    }

                    units.add(Unit(base + vowel, true, hasSchwa, hasMatra, suf))
                    i++
                }
                ch == ANUSVARA || ch == CHANDRABINDU -> {
                    units.add(Unit("n", false, false, false))
                    i++
                }
                else -> {
                    // Digits or stray combining marks
                    val mapped = if (ch in '०'..'९') ('0' + (ch - '०')).toString() else ""
                    if (mapped.isNotEmpty()) units.add(Unit(mapped, false, false, false))
                    i++
                }
            }
        }

        // Hindi schwa-deletion rule (makes "हटाना पड़ेगा" -> "hatana padega", "नमकीन" -> "namkin", "शर्म" -> "sharm"):
        // 1. Always drop final inherent 'a' on multi-unit words
        // 2. Drop medial inherent 'a' when surrounded by vowel-bearing syllables (VCaCV -> VCCV)
        val out = StringBuilder()
        for (idx in units.indices) {
            val u = units[idx]
            out.append(u.text)
            if (u.hasSchwa) {
                val isLast = idx == units.lastIndex
                val keepSchwa = when {
                    isLast -> units.size == 1 // keep 'a' only on single-consonant words like "na"/"ba"
                    idx + 1 == units.lastIndex -> {
                        val next = units[idx + 1]
                        // Keep 'a' before a vowelless final consonant ("bhar", "kal", "ghar")
                        next.isConsonant && next.hasSchwa && !next.hasLongOrMatra
                    }
                    else -> {
                        val prevHasVowel = idx > 0 && (units[idx - 1].hasSchwa || units[idx - 1].hasLongOrMatra)
                        val nextHasVowel = units[idx + 1].hasLongOrMatra || units[idx + 1].hasSchwa
                        // Classic Hindi medial schwa deletion: drop 'a' in CVCV -> CCV when prev & next both have vowels
                        !(prevHasVowel && nextHasVowel && units[idx + 1].isConsonant && units[idx + 1].hasLongOrMatra)
                    }
                }
                if (keepSchwa) out.append('a')
            }
            out.append(u.suffix)
        }
        return out.toString()
    }
}
