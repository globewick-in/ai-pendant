package `in`.globewick.daynotes

/** Tells a promise ("bhej dunga") from a request ("bhej dijiye") by the verb. Null when the words do not settle it. */
object Cues {
    private val promise = Regex("(ूंगा|ूँगा|ूंगी|ूँगी|ऊंगा|ऊँगा|ऊंगी|ऊँगी|ुंगा|ुंगी|उंगा|उंगी|ेंगे|एंगे)$|^(unga|ungi|\\w+(unga|oonga|ungi|oongi|enge))$")
    private val doing = Regex("(देता|देती|भेजता|भेजती|करता|करती|लेता|लेती|बताता|बताती|deta|deti|bhejta|bhejti|karta|karti|leta|leti|batata|batati) (हूं|हूँ|हु|हैं|hu|hoon|hun|hain)")
    private val request = Regex("(िए|िये|िएगा|ियेगा|ीजिए|ीजिये)$|^(देना|भेजो|भेजना|करो|करना|कर दो|बताओ|बताना|रखना|do|dena|bhejo|bhejna|karo|karna|batao|batana|\\w+(iye|iyega|jiye|jiyega|iega))$")
    private val giveIt = Regex("(भेज|कर|दे|बता|रख|बना|bhej|kar|de|bata|rakh|bana) (दो|do)( |$)") // "दो" alone can also mean two
    private val notAsking = setOf("चाहिए", "चाहिये", "इसलिए", "इसलिये", "लिए", "लिये", "बताइए", "बताइये", "बोलिए", "बोलिये", "सुनिए", "सुनिये", "चलिए", "चलिये", "देखिए", "देखिये", "chahiye", "isliye", "liye", "bataiye", "boliye", "suniye", "chaliye", "dekhiye")
    private val will = Regex("\\b(i will|i'll|we will|we'll|let me)\\b"); private val please = Regex("\\b(please|can you|could you|will you)\\b|प्लीज|प्लीज़")

    /** True for a promise, false for a request. */
    fun promise(text: String): Boolean? {
        val t = text.lowercase().trim(); val w = t.split(Regex("[\\s,.?!।]+")).filter { it.isNotEmpty() }
        val p = w.any { promise.containsMatchIn(it) } || doing.containsMatchIn(t) || will.containsMatchIn(t)
        val r = w.any { it !in notAsking && request.containsMatchIn(it) } || w.lastOrNull() == "दो" || giveIt.containsMatchIn(t) || please.containsMatchIn(t)
        return if (p == r) null else p
    }
}
