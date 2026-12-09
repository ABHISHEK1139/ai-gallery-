package com.example.search

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Advanced fuzzy matching primitives powering SQLite FTS5/FTS4 inverted indexing and verification
 * for exact/fuzzy person names and structured ID numbers (Aadhaar, PAN, vehicle plates, invoices,
 * phone/account numbers).
 *
 * Algorithms implemented:
 * 1. Optimal String Alignment (Damerau-Levenshtein) distance with adjacent transposition cost = 1.
 * 2. OCR-weighted Damerau-Levenshtein distance (lookalike pairs 0/O/Q, 1/I/L, 5/S, 8/B, 2/Z, 6/G cost 0.25).
 * 3. Jaro-Winkler prefix-boosted string similarity for multi-syllable person names.
 * 4. Indic + English phonetic encoder (collapses aspirated/geminate/vowel variants like
 *    Bharat/Bhaarat/Bharath, Shweta/Sweta, Abhishek/Abishek, Krishnamurthy/Krishnamurti).
 * 5. Boundary-padded character trigrams (`n3_*`) and ID trigrams (`id3_*`) for O(log N) SQLite FTS5
 *    inverted-index candidate retrieval across 20,000+ media items.
 */
object FtsFuzzyAlgorithms {

    enum class MatchTier {
        EXACT,
        PHONETIC_OR_OCR_NEAR,
        FUZZY_EDIT,
        NONE
    }

    data class FuzzyIndexDocument(
        val personExactTokens: String,
        val personPhoneticTokens: String,
        val personNgramTokens: String,
        val idExactTokens: String,
        val idConfusableTokens: String,
        val idNgramTokens: String
    ) {
        val isEmpty: Boolean
            get() = personExactTokens.isBlank() &&
                personPhoneticTokens.isBlank() &&
                personNgramTokens.isBlank() &&
                idExactTokens.isBlank() &&
                idConfusableTokens.isBlank() &&
                idNgramTokens.isBlank()
    }

    data class PersonMatchScore(
        val tier: MatchTier,
        val similarity: Double,
        val matchedToken: String
    )

    data class IdMatchScore(
        val tier: MatchTier,
        val similarity: Double,
        val weightedDistance: Double,
        val matchedCode: String
    )

    private val NON_ALNUM_RE = Regex("""[^a-z0-9\p{L}\p{N}]+""")
    private val LATIN_WORD_RE = Regex("""[A-Za-z][A-Za-z']{2,29}""")

    // OCR-lookalike confusion groups: substitutions within the same group incur low OCR cost (0.25)
    private val OCR_GROUPS: Map<Char, Int> = mapOf(
        '0' to 1, 'o' to 1, 'q' to 1, 'd' to 1,
        '1' to 2, 'i' to 2, 'l' to 2, '|' to 2,
        '5' to 3, 's' to 3,
        '8' to 4, 'b' to 4,
        '2' to 5, 'z' to 5,
        '6' to 6, 'g' to 6
    )

    private val COMMON_NON_NAME_WORDS = setOf(
        "the", "and", "for", "with", "from", "this", "that", "photo", "video", "image",
        "camera", "screenshot", "whatsapp", "download", "govt", "government", "india",
        "authority", "unique", "identification", "income", "tax", "department", "permanent",
        "account", "number", "date", "birth", "male", "female", "address", "valid", "issued",
        "vehicle", "registration", "invoice", "receipt", "order", "total", "amount", "paid",
        "smiling", "wearing", "standing", "sitting", "outdoor", "indoor", "wedding", "birthday",
        "winter", "summer", "night", "morning", "evening", "sunset", "beach", "mountain", "food"
    )

    /**
     * Optimal String Alignment (Damerau-Levenshtein) distance where adjacent character
     * transpositions (e.g., "Bahrat" <-> "Bharat", "1433" <-> "1343") have edit cost 1.
     */
    fun damerauLevenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val m = a.length
        val n = b.length
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j

        for (i in 1..m) {
            val ai = a[i - 1]
            for (j in 1..n) {
                val bj = b[j - 1]
                val cost = if (ai == bj) 0 else 1
                var best = min(
                    min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                    dp[i - 1][j - 1] + cost
                )
                if (i > 1 && j > 1 && ai == b[j - 2] && a[i - 2] == bj) {
                    best = min(best, dp[i - 2][j - 2] + 1)
                }
                dp[i][j] = best
            }
        }
        return dp[m][n]
    }

    /**
     * OCR-weighted Damerau-Levenshtein distance tailored to ID numbers, license plates,
     * PAN, Aadhaar, and serial codes:
     * - Exact char match: 0.0
     * - OCR lookalike substitution (0/O/Q, 1/I/L, 5/S, 8/B, 2/Z, 6/G): 0.25
     * - Adjacent transposition (e.g. 9012 <-> 9021): 0.85
     * - Standard substitution / insertion / deletion: 1.0
     */
    fun ocrWeightedDamerauDistance(aRaw: String, bRaw: String): Double {
        val a = aRaw.lowercase(Locale.US)
        val b = bRaw.lowercase(Locale.US)
        if (a == b) return 0.0
        if (a.isEmpty()) return b.length.toDouble()
        if (b.isEmpty()) return a.length.toDouble()
        val m = a.length
        val n = b.length
        val dp = Array(m + 1) { DoubleArray(n + 1) }
        for (i in 0..m) dp[i][0] = i.toDouble()
        for (j in 0..n) dp[0][j] = j.toDouble()

        for (i in 1..m) {
            val ai = a[i - 1]
            for (j in 1..n) {
                val bj = b[j - 1]
                val subCost = when {
                    ai == bj -> 0.0
                    areOcrConfusable(ai, bj) -> 0.25
                    else -> 1.0
                }
                var best = min(
                    min(dp[i - 1][j] + 1.0, dp[i][j - 1] + 1.0),
                    dp[i - 1][j - 1] + subCost
                )
                if (i > 1 && j > 1 && ai == b[j - 2] && a[i - 2] == bj) {
                    best = min(best, dp[i - 2][j - 2] + 0.85)
                }
                dp[i][j] = best
            }
        }
        return dp[m][n]
    }

    fun areOcrConfusable(a: Char, b: Char): Boolean {
        val al = a.lowercaseChar()
        val bl = b.lowercaseChar()
        if (al == bl) return true
        // Strict primary pairs (O/Q/0, I/L/1, S/5, B/8, Z/2, G/6) — avoid false D<->0 unless digit vs O
        if ((al == 'd' && bl != '0') || (bl == 'd' && al != '0')) return false
        val ga = OCR_GROUPS[al] ?: return false
        val gb = OCR_GROUPS[bl] ?: return false
        return ga == gb
    }

    /**
     * Jaro-Winkler similarity in `[0.0, 1.0]` with standard prefix scaling `p = 0.1` (max 4 chars).
     * Excels at multi-syllable person names ("Krishnamurthy" vs "Krishnamurti", "Aishwarya" vs "Aishwaria").
     */
    fun jaroWinklerSimilarity(s1Raw: String, s2Raw: String): Double {
        val s1 = s1Raw.lowercase(Locale.US)
        val s2 = s2Raw.lowercase(Locale.US)
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0

        val matchWindow = (max(s1.length, s2.length) / 2 - 1).coerceAtLeast(0)
        val s1Matches = BooleanArray(s1.length)
        val s2Matches = BooleanArray(s2.length)

        var matches = 0
        for (i in s1.indices) {
            val start = max(0, i - matchWindow)
            val end = min(i + matchWindow + 1, s2.length)
            for (j in start until end) {
                if (s2Matches[j] || s1[i] != s2[j]) continue
                s1Matches[i] = true
                s2Matches[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0.0

        var transpositions = 0
        var k = 0
        for (i in s1.indices) {
            if (!s1Matches[i]) continue
            while (!s2Matches[k]) k++
            if (s1[i] != s2[k]) transpositions++
            k++
        }

        val m = matches.toDouble()
        val jaro = (m / s1.length + m / s2.length + (m - transpositions / 2.0) / m) / 3.0

        var prefixLen = 0
        val maxPrefix = min(4, min(s1.length, s2.length))
        while (prefixLen < maxPrefix && s1[prefixLen] == s2[prefixLen]) {
            prefixLen++
        }
        return (jaro + prefixLen * 0.1 * (1.0 - jaro)).coerceIn(0.0, 1.0)
    }

    /**
     * Indic + English phonetic encoder designed for Indian and international personal names.
     * Collapses:
     * - Aspirated Hindi consonants (`bh->b`, `ph->f`, `th->t`, `dh->d`, `kh->k`, `gh->g`, `jh->j`, `chh->c`, `ch->c`)
     * - Sibilant & labial equivalents (`sh->s`, `w->v`, `z->j`, `q->k`, `c->k` except `ch`)
     * - Vowel elongations (`aa->a`, `ee/iy->i`, `oo/uu->u`, `y->i`) and interior vowel elision
     * - Geminate (double) letters (`bb->b`, `rr->r`, `tt->t`, `nn->n`)
     */
    fun indicPhoneticKey(raw: String): String {
        val clean = raw.trim().lowercase(Locale.US).filter { it in 'a'..'z' }
        if (clean.length < 2) return clean

        val chSentinel = "\u0001"
        var s = clean
            .replace("chh", chSentinel)
            .replace("ch", chSentinel)
            .replace("sh", "s")
            .replace("bh", "b")
            .replace("ph", "f")
            .replace("th", "t")
            .replace("dh", "d")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("jh", "j")
            .replace("rh", "r")
            .replace("ks", "x")
            .replace("ck", "k")
            .replace("w", "v")
            .replace("q", "k")
            .replace("z", "j")
            .replace("y", "i")

        // Keep 'c' from 'ch'/'chh' distinct from 'k' so "chandra" (cndr) doesn't collide
        // with "kandra" (kndr), while hard 'c' before a/o/u/consonant becomes 'k'.
        val mapped = StringBuilder(s.length)
        for (i in s.indices) {
            val ch = s[i]
            val next = s.getOrNull(i + 1)
            val out = when {
                ch == '\u0001' -> 'c'
                ch == 'c' && (next == null || next !in setOf('e', 'i')) -> 'k'
                else -> ch
            }
            if (mapped.isEmpty() || mapped.last() != out) {
                mapped.append(out)
            }
        }
        s = mapped.toString()

        // Preserve leading vowel if present, strip interior vowels and trailing silent 'h'/'a'
        val out = StringBuilder(s.length)
        for (i in s.indices) {
            val ch = s[i]
            val isVowel = ch in "aeiou"
            if (i == 0) {
                out.append(ch)
            } else if (!isVowel && ch != 'h') {
                if (out.isEmpty() || out.last() != ch) {
                    out.append(ch)
                }
            }
        }
        val key = out.toString()
        return if (key.length >= 2) key else s.take(4)
    }

    /**
     * Generates boundary-padded character trigrams (`ng*`) for FTS5/FTS4 inverted indexing of person names.
     * Example: `"bharat"` -> `["ng0bh", "ngbha", "nghar", "ngara", "ngrat", "ngat0"]`.
     * Uses pure alphanumeric tokens (no underscores) so SQLite `unicode61` never splits them.
     */
    fun personNgramTokens(rawToken: String): List<String> {
        val clean = rawToken.trim().lowercase(Locale.US).filter { it.isLetterOrDigit() }
        if (clean.length < 3) return emptyList()
        val padded = "0${clean}0"
        val out = LinkedHashSet<String>()
        for (i in 0..(padded.length - 3)) {
            out.add("ng${padded.substring(i, i + 3)}")
        }
        return out.toList()
    }

    /**
     * Generates sliding character 3-grams (`ig*`) over an OCR-confusable canonical ID string
     * so SQLite FTS5/FTS4 can retrieve near-exact ID numbers (including 1-2 char typos, transpositions,
     * and partial suffix/substring queries) in O(log N).
     */
    fun idNgramTokens(normalizedOrConfusableId: String): List<String> {
        val canon = IdentifierQueryClassifier.ocrConfusableKey(
            IdentifierQueryClassifier.normalizeCode(normalizedOrConfusableId)
        )
        if (canon.length < 4) return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0..(canon.length - 3)) {
            out.add("ig${canon.substring(i, i + 3)}")
        }
        // Also emit last-4 suffix token for quick trailing-digit lookup (e.g. Aadhaar/card/plate last 4)
        if (canon.length >= 6) {
            out.add("is${canon.takeLast(4)}")
        }
        return out.toList()
    }

    /**
     * Extracts all indexable identifier codes from OCR text, captions, notes, transcripts, and filenames.
     * Captures Aadhaar 4-4-4, Indian PAN, Vehicle plates, phone numbers, invoice/order codes, and
     * contiguous 5+ digit or mixed alphanumeric IDs.
     */
    fun extractIndexableIdentifiers(vararg texts: String): List<String> {
        val codes = LinkedHashSet<String>()
        for (text in texts) {
            if (text.isBlank()) continue
            val analysis = IdentifierQueryClassifier.analyze(text)
            for (code in analysis.identifierTokens) {
                if (code.length >= 5) codes.add(code)
            }
            // Also catch any remaining standalone 5+ char alphanumeric/numeric code chunks in OCR
            val rawTokens = text.split(Regex("""[\s,;()\[\]]+"""))
            for (raw in rawTokens) {
                val norm = IdentifierQueryClassifier.normalizeCode(raw)
                if (norm.length in 5..24) {
                    val digits = norm.count { it.isDigit() }
                    val letters = norm.count { it.isLetter() }
                    if ((digits >= 5 && letters == 0) || (digits >= 2 && letters >= 1)) {
                        codes.add(norm)
                    }
                }
            }
        }
        return codes.take(40).toList()
    }

    /**
     * Builds all fuzzy-index fields for `media_fuzzy_fts` from a media item's metadata and text.
     */
    fun buildFuzzyIndexDocument(
        peopleText: String,
        ocrText: String,
        sceneText: String,
        memoryNoteText: String,
        albumText: String,
        transcriptText: String = ""
    ): FuzzyIndexDocument {
        val personExact = LinkedHashSet<String>()
        val personPhonetic = LinkedHashSet<String>()
        val personNgrams = LinkedHashSet<String>()

        fun indexPersonPhrase(phrase: String, includeJoinedFull: Boolean) {
            val words = phrase
                .split(NON_ALNUM_RE)
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.length >= 2 && it !in COMMON_NON_NAME_WORDS && it.any { ch -> ch.isLetter() } }
            if (words.isEmpty()) return
            for (w in words) {
                personExact.add(w)
                val phon = indicPhoneticKey(w)
                if (phon.length >= 2) personPhonetic.add("px$phon")
                personNgrams.addAll(personNgramTokens(w))
            }
            if (includeJoinedFull && words.size in 2..4) {
                val joined = words.joinToString("")
                if (joined.length in 5..36) {
                    personExact.add(joined)
                    val joinedPhon = indicPhoneticKey(joined)
                    if (joinedPhon.length >= 3) personPhonetic.add("px$joinedPhon")
                }
            }
        }

        // 1. Primary face-tagged people names, relationships, and aliases
        if (peopleText.isNotBlank()) {
            // peopleText may contain multi-word names separated by spaces; index tokens + adjacent bigrams
            indexPersonPhrase(peopleText, includeJoinedFull = false)
            val pWords = peopleText
                .split(NON_ALNUM_RE)
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.length >= 2 && it.any { ch -> ch.isLetter() } }
            for (i in 0 until (pWords.size - 1)) {
                val pair = pWords[i] + pWords[i + 1]
                if (pair.length in 5..36) {
                    personExact.add(pair)
                    val pairPhon = indicPhoneticKey(pair)
                    if (pairPhon.length >= 3) personPhonetic.add("px$pairPhon")
                }
            }
        }

        // 2. Proper-name-like words in OCR, memory notes, and captions (so printed IDs/invitations
        //    with person names like "Bharat Sharma" are also fuzzy-searchable via FTS5 even without faces!)
        val secondaryNameText = listOf(ocrText, memoryNoteText, sceneText)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (secondaryNameText.isNotBlank()) {
            val seenSecondary = LinkedHashSet<String>()
            for (m in LATIN_WORD_RE.findAll(secondaryNameText)) {
                val w = m.value.lowercase(Locale.US).trim('\'')
                if (w.length in 3..24 && w !in COMMON_NON_NAME_WORDS && seenSecondary.size < 36) {
                    seenSecondary.add(w)
                }
            }
            for (w in seenSecondary) {
                personExact.add(w)
                val phon = indicPhoneticKey(w)
                if (phon.length >= 2) personPhonetic.add("px$phon")
                personNgrams.addAll(personNgramTokens(w))
            }
        }

        // 3. Structured IDs (Aadhaar, PAN, Vehicle Plates, Invoices, Phone/Account Numbers)
        val extractedIds = extractIndexableIdentifiers(ocrText, memoryNoteText, sceneText, albumText, transcriptText)
        val idExact = LinkedHashSet<String>()
        val idConfusable = LinkedHashSet<String>()
        val idNgrams = LinkedHashSet<String>()
        for (code in extractedIds) {
            idExact.add("ix$code")
            val conf = IdentifierQueryClassifier.ocrConfusableKey(code)
            idConfusable.add("ic$conf")
            idNgrams.addAll(idNgramTokens(conf))
        }

        return FuzzyIndexDocument(
            personExactTokens = personExact.take(120).joinToString(" "),
            personPhoneticTokens = personPhonetic.take(120).joinToString(" "),
            personNgramTokens = personNgrams.take(260).joinToString(" "),
            idExactTokens = idExact.joinToString(" "),
            idConfusableTokens = idConfusable.joinToString(" "),
            idNgramTokens = idNgrams.take(260).joinToString(" ")
        )
    }

    /**
     * Scores a query person name token against a candidate person token using Exact,
     * Indic Phonetic, Damerau-Levenshtein, and Jaro-Winkler algorithms.
     */
    fun scorePersonTokenMatch(
        queryRaw: String,
        candidateRaw: String,
        strictExact: Boolean = false
    ): PersonMatchScore {
        val q = queryRaw.trim().lowercase(Locale.US).filter { it.isLetterOrDigit() }
        val c = candidateRaw.trim().lowercase(Locale.US).filter { it.isLetterOrDigit() }
        if (q.isEmpty() || c.isEmpty()) return PersonMatchScore(MatchTier.NONE, 0.0, "")

        if (q == c) {
            return PersonMatchScore(MatchTier.EXACT, 1.0, c)
        }
        if (strictExact) {
            return PersonMatchScore(MatchTier.NONE, 0.0, "")
        }

        val maxLen = max(q.length, c.length)
        val lenDiff = abs(q.length - c.length)
        val dlDist = damerauLevenshtein(q, c)
        val jw = jaroWinklerSimilarity(q, c)

        // 1. Indic phonetic key equality with length/similarity guard to prevent unrelated collisions
        val qPhon = indicPhoneticKey(q)
        val cPhon = indicPhoneticKey(c)
        if (qPhon.length >= 3 && qPhon == cPhon && lenDiff <= 3 && jw >= 0.76) {
            val sim = (0.86 + 0.12 * jw).coerceAtMost(0.96)
            return PersonMatchScore(MatchTier.PHONETIC_OR_OCR_NEAR, sim, c)
        }

        // 2. Damerau-Levenshtein (handles transpositions like Bahrat <-> Bharat as edit distance 1)
        val maxAllowedDl = when {
            maxLen <= 3 -> 0
            maxLen <= 6 -> 1
            else -> 2
        }
        val passesShortWordLeadGuard = maxLen > 4 ||
            q[0] == c[0] ||
            (q.length >= 2 && c.length >= 2 && q[0] == c[1] && q[1] == c[0])
        if (passesShortWordLeadGuard && dlDist <= maxAllowedDl && lenDiff <= maxAllowedDl) {
            val dlSim = 1.0 - (dlDist.toDouble() / maxLen.toDouble())
            val combined = (0.55 * dlSim + 0.45 * jw).coerceIn(0.0, 0.95)
            if (combined >= 0.72) {
                return PersonMatchScore(MatchTier.FUZZY_EDIT, combined, c)
            }
        }

        // 3. Jaro-Winkler high-confidence match for long multi-syllable names (e.g., Krishnamurthy <-> Krishnamurti)
        if (q.length >= 6 && c.length >= 6 && lenDiff <= 3 && jw >= 0.88 && dlDist <= 3) {
            return PersonMatchScore(MatchTier.FUZZY_EDIT, jw.coerceAtMost(0.92), c)
        }

        return PersonMatchScore(MatchTier.NONE, 0.0, "")
    }

    /**
     * Scores a normalized query ID against an indexed candidate ID using:
     * 1. Exact equality / exact contiguous substring (`MatchTier.EXACT`)
     * 2. OCR-confusable canonical equality (`MatchTier.PHONETIC_OR_OCR_NEAR`, e.g., `MH12DEI433` <-> `MH12DE1433`)
     * 3. OCR-weighted Damerau-Levenshtein tolerance (`MatchTier.FUZZY_EDIT`, handles 1-char typo or
     *    digit transposition like `123456789021` <-> `123456789012`, and up to 2 edits on 10+ char IDs)
     */
    fun scoreIdentifierMatch(
        queryNormalizedRaw: String,
        candidateNormalizedRaw: String,
        strictExact: Boolean = false
    ): IdMatchScore {
        val q = IdentifierQueryClassifier.normalizeCode(queryNormalizedRaw)
        val c = IdentifierQueryClassifier.normalizeCode(candidateNormalizedRaw)
        if (q.length < 4 || c.length < 4) return IdMatchScore(MatchTier.NONE, 0.0, Double.MAX_VALUE, "")

        if (q == c) {
            return IdMatchScore(MatchTier.EXACT, 1.0, 0.0, c)
        }
        if (c.contains(q) && q.length >= 5) {
            // Exact contiguous substring match (e.g. searching last 6-8 digits of an ID/account/phone)
            val ratio = q.length.toDouble() / c.length.toDouble()
            return IdMatchScore(MatchTier.EXACT, (0.94 + 0.05 * ratio).coerceAtMost(0.99), 0.0, c)
        }
        if (strictExact) {
            return IdMatchScore(MatchTier.NONE, 0.0, Double.MAX_VALUE, "")
        }

        val qConf = IdentifierQueryClassifier.ocrConfusableKey(q)
        val cConf = IdentifierQueryClassifier.ocrConfusableKey(c)
        if (qConf == cConf || (q.length >= 5 && cConf.contains(qConf))) {
            val wDist = ocrWeightedDamerauDistance(q, if (qConf == cConf) c else q)
            return IdMatchScore(
                tier = MatchTier.PHONETIC_OR_OCR_NEAR,
                similarity = 0.94,
                weightedDistance = wDist.coerceAtLeast(0.25),
                matchedCode = c
            )
        }

        // OCR-weighted Damerau-Levenshtein tolerance
        val maxLen = max(q.length, c.length)
        val lenDiff = abs(q.length - c.length)
        val maxAllowedWeighted = when {
            q.length < 6 -> 0.50 // Short 5-char codes only allow OCR-confusable substitutions
            q.length < 10 -> 1.25 // Standard codes (plates, invoices) allow 1 edit or transposition + OCR confusion
            else -> 2.0 // Long IDs (10-16 char Aadhaar, PAN, passport, account numbers) allow up to 2 edits
        }
        if (lenDiff <= 2) {
            val wDist = ocrWeightedDamerauDistance(q, c)
            if (wDist <= maxAllowedWeighted) {
                val sim = (1.0 - (wDist / maxLen.toDouble())).coerceIn(0.72, 0.92)
                return IdMatchScore(MatchTier.FUZZY_EDIT, sim, wDist, c)
            }
        }

        // Sliding window check if candidate is slightly longer than query (e.g. prefix/suffix around an ID)
        if (c.length > q.length && q.length >= 6 && c.length - q.length <= 10) {
            var bestDist = Double.MAX_VALUE
            for (start in 0..(c.length - q.length)) {
                val window = c.substring(start, start + q.length)
                val d = ocrWeightedDamerauDistance(q, window)
                if (d < bestDist) bestDist = d
            }
            if (bestDist <= maxAllowedWeighted) {
                val sim = (1.0 - (bestDist / q.length.toDouble())).coerceIn(0.72, 0.90)
                return IdMatchScore(MatchTier.FUZZY_EDIT, sim, bestDist, c)
            }
        }

        return IdMatchScore(MatchTier.NONE, 0.0, Double.MAX_VALUE, "")
    }
}
