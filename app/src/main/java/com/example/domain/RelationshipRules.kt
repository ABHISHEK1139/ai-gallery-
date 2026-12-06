package com.example.domain

data class RelationshipPreset(
    val key: String,
    val label: String,
    val isSelf: Boolean = false,
    val defaultAliases: List<String>
)

object RelationshipRules {

    val PRESETS: List<RelationshipPreset> = listOf(
        RelationshipPreset("me", "Me (Self)", isSelf = true, defaultAliases = listOf("me", "i", "myself", "mera", "meri", "main", "मैं")),
        RelationshipPreset("sister", "Sister", defaultAliases = listOf("sister", "sis", "didi", "behen", "behan", "दीदी", "बहन")),
        RelationshipPreset("brother", "Brother", defaultAliases = listOf("brother", "bro", "bhaiya", "bhai", "भैया", "भाई")),
        RelationshipPreset("mom", "Mom", defaultAliases = listOf("mom", "mother", "maa", "mummy", "amma", "aai", "माँ", "मम्मी")),
        RelationshipPreset("dad", "Dad", defaultAliases = listOf("dad", "father", "papa", "paa", "abba", "baba", "पापा", "पिता")),
        RelationshipPreset("grandmother", "Grandmother", defaultAliases = listOf("grandmother", "grandma", "dadi", "nani", "aaji", "दादी", "नानी")),
        RelationshipPreset("grandfather", "Grandfather", defaultAliases = listOf("grandfather", "grandpa", "dada", "nana", "aajo", "दादा", "नाना")),
        RelationshipPreset("son", "Son", defaultAliases = listOf("son", "beta", "boy", "बेटा")),
        RelationshipPreset("daughter", "Daughter", defaultAliases = listOf("daughter", "beti", "girl", "बेटी")),
        RelationshipPreset("spouse", "Spouse", defaultAliases = listOf("spouse", "wife", "husband", "pati", "patni", "biwi", "पत्नी", "पति")),
        RelationshipPreset("in_law", "In-Law", defaultAliases = listOf("bhabhi", "jija", "jiju", "devar", "nanad", "भाभी", "जीजा")),
        RelationshipPreset("uncle_aunt", "Uncle / Aunt", defaultAliases = listOf("chacha", "chachi", "mama", "mami", "mausi", "bua", "tau", "uncle", "aunt", "चाचा", "मामा", "मौसी", "बुआ")),
        RelationshipPreset("cousin", "Cousin", defaultAliases = listOf("cousin")),
        RelationshipPreset("friend", "Friend", defaultAliases = listOf("friend", "dost", "yaar", "दोस्त")),
        RelationshipPreset("pet", "Pet", defaultAliases = listOf("pet", "dog", "cat", "puppy", "kitty", "कुत्ता", "बिल्ली")),
        RelationshipPreset("custom", "Custom", defaultAliases = emptyList())
    )

    fun defaultAliasesFor(relationshipKey: String?): List<String> {
        if (relationshipKey.isNullOrBlank()) return emptyList()
        return PRESETS.firstOrNull { it.key.equals(relationshipKey, ignoreCase = true) }
            ?.defaultAliases
            ?: emptyList()
    }

    val SOLAR_KEYWORDS: Map<String, List<String>> = mapOf(
        "night" to listOf("night", "twilight", "dusk_dawn"),
        "raat" to listOf("night", "twilight", "dusk_dawn"),
        "रात" to listOf("night", "twilight", "dusk_dawn"),
        "midnight" to listOf("night"),
        "dark" to listOf("night", "twilight"),
        "evening" to listOf("golden_hour", "twilight", "dusk_dawn"),
        "shaam" to listOf("golden_hour", "twilight", "dusk_dawn"),
        "शाम" to listOf("golden_hour", "twilight", "dusk_dawn"),
        "sunset" to listOf("golden_hour", "twilight"),
        "golden" to listOf("golden_hour"),
        "day" to listOf("day"),
        "daytime" to listOf("day"),
        "din" to listOf("day"),
        "दिन" to listOf("day"),
        "dopahar" to listOf("day"),
        "afternoon" to listOf("day"),
        "morning" to listOf("day", "golden_hour"),
        "subah" to listOf("day", "golden_hour"),
        "सुबह" to listOf("day", "golden_hour"),
        "sunrise" to listOf("golden_hour", "twilight")
    )

    val VIDEO_KEYWORDS = setOf("video", "videos", "clip", "clips", "recording", "वीडियो", "क्लिप")
    val PHOTO_KEYWORDS = setOf("photo", "photos", "picture", "pictures", "pic", "pics", "image", "फोटो", "तस्वीर")
    val SCREENSHOT_KEYWORDS = setOf("screenshot", "screenshots", "screen", "स्क्रीनशॉट")

    /**
     * Action synonyms expand concepts like "gifting" into weaker visual hints ("giving", "handing", "present").
     */
    val ACTION_SYNONYMS: Map<String, List<String>> = mapOf(
        "gifting" to listOf("giving", "handing", "present", "gift", "box"),
        "gift" to listOf("giving", "handing", "present", "gifting"),
        "telling" to listOf("saying", "speaking", "talking", "told"),
        "saying" to listOf("telling", "speaking", "talking", "said"),
        "boat" to listOf("boat", "boating", "watercraft", "river", "canoe", "ferry", "ship", "नाव"),
        "नाव" to listOf("boat", "boating", "river", "watercraft"),
        "book" to listOf("book", "reading", "novel", "diary", "किताब"),
        "किताब" to listOf("book", "reading", "novel")
    )

    val STOP_WORDS = setOf(
        "a", "an", "the", "in", "on", "at", "of", "to", "for", "with", "my", "our", "and",
        "ke", "ki", "ka", "saath", "sath", "mein", "me", "wali", "wala", "ko", "se", "par",
        "के", "की", "का", "साथ", "में", "वाली", "वाला", "को", "से", "पर", "is", "was", "are"
    )

    val MONTHS: Map<String, Int> = mapOf(
        "january" to 1, "jan" to 1,
        "february" to 2, "feb" to 2,
        "march" to 3, "mar" to 3,
        "april" to 4, "apr" to 4,
        "may" to 5,
        "june" to 6, "jun" to 6,
        "july" to 7, "jul" to 7,
        "august" to 8, "aug" to 8,
        "september" to 9, "sep" to 9, "sept" to 9,
        "october" to 10, "oct" to 10,
        "november" to 11, "nov" to 11,
        "december" to 12, "dec" to 12
    )
}
