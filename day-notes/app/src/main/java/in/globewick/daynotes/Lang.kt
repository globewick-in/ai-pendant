package `in`.globewick.daynotes

/** Tells Hindi, Hinglish and English apart, by the words that were heard, and writes each the way people do. */
object Lang {
    /** Words no Hindi sentence gets by without. The Hindi model does not produce them from English speech. */
    private val hindi = ("है हैं हूँ हूं हो था थी थे का के की को में से पे ने और या नहीं ना मत मैं मेरा मेरे मेरी मुझे हम हमारा हमारे हमारी हमें तू तुम तेरा तेरे तुझे तुम्हारा आप आपका आपके आपकी आपको आपने अपना अपने अपनी यह ये इस इसका इसके इसकी इसको वह वो उस उसका उसके उसकी उसको उन उन्होंने " +
        "क्या क्यों कैसे कैसा कब कहाँ कहां कौन कितना कितने कितनी कर करना करने करो करके करता करते करती करेगा करेंगे किया की रहा रहे रही गया गए गई जा जाए जाओ जाता जायगा जाएगा दे दो देना दिया ले लेना लिया बता बताओ बोल बोलो देख देखो अच्छा ठीक सही अब अभी फिर तो भी ही कुछ कोई सब एक बहुत थोड़ा यहाँ यहां वहाँ वहां जब तब तक लिए वाला वाले वाली भाई यार अरे हाँ हां चाहिए सकता सकते सकती बात लेकिन मगर अगर क्योंकि साथ पास बाद पहले आज कल").split(' ').toSet()
    // English words as the Hindi model spells them
    private val english: Map<String, String> = ("recording:रिकॉर्डिंग|record:रिकॉर्ड,रेकॉर्ड|meeting:मीटिंग|call:कॉल|calls:कॉल्स|client:क्लाइंट,क्लाइन्ट,कलाइंट,क्लायंट|clients:क्लाइंट्स|budget:बजट,बुदगट|campaign:कैंपेन,कैंपन|campaigns:कैंपेन्स|launch:लॉन्च,लॉच|confirm:कंफर्म,कन्फर्म|report:रिपोर्ट|reports:रिपोर्ट्स|project:प्रोजेक्ट|projects:प्रोजेक्ट्स|product:प्रोडक्ट|products:प्रोडक्ट्स|phone:फोन|mobile:मोबाइल|app:ऐप,एप,ऐप्प|application:एप्लीकेशन,ऐप्लिकेशन|web:वेब|and:एंड|then:तें|actually:एक्टुअली|easily:ईसिली,ईज़िली|setup:सेतूप|damage:डैमेज,दमगे|wiring:वायरिंग,विरिंग|plugin:प्लगइन,प्लगिंग|floating:फ्लोटिंग,प्लोटिंग|extension:एक्सटेंशन,एक्स्टेंशन|board:बोर्ड|center:सेंटर|cake:केक|glue:ग्लू|stick:स्टिक|stacking:स्टेकिंग,स्टैकिंग|notice:नोटिस|examine:एग्जामिन,एक्समिन|realize:रियलाइज|use:यूस|website:वेबसाइट|site:साइट|online:ऑनलाइन|offline:ऑफलाइन,ऑफ्लीन|business:बिजनेस,बिज़नेस|marketing:मार्केटिंग|market:मार्केट|sales:सेल्स|sale:सेल|team:टीम|office:ऑफिस|manager:मैनेजर|boss:बॉस|company:कंपनी,कम्पनी|problem:प्रॉब्लम,प्रोब्लम|issue:इशू,इश्यू|issues:इशूज|solution:सॉल्यूशन,सोल्यूशन|plan:प्लान,प्लैन|planning:प्लानिंग|idea:आइडिया|ideas:आइडियाज|design:डिजाइन,डिज़ाइन|designer:डिजाइनर|creative:क्रिएटिव|creatives:क्रिएटिव्स,क्रिएटिवस|content:कंटेंट,कॉन्टेंट|video:वीडियो,विडियो|videos:वीडियोज|reel:रील|reels:रील्स|post:पोस्ट|posts:पोस्ट्स|story:स्टोरी|script:स्क्रिप्ट|ads:ऐड्स,एड्स|ad:ऐड|lead:लीड|leads:लीड्स|order:ऑर्डर|orders:ऑर्डर्स|delivery:डिलीवरी|payment:पेमेंट|price:प्राइस,प्राईस|pricing:प्राइसिंग|discount:डिस्काउंट|offer:ऑफर|customer:कस्टमर|customers:कस्टमर्स|brand:ब्रांड,ब्रैंड|target:टारगेट|result:रिजल्ट,रिज़ल्ट|results:रिजल्ट्स|performance:परफॉर्मेंस|growth:ग्रोथ|scale:स्केल|revenue:रेवेन्यू|profit:प्रॉफिट|loss:लॉस|cost:कॉस्ट|investment:इन्वेस्टमेंट,इनवेस्टमेंट|investor:इन्वेस्टर|funding:फंडिंग|account:अकाउंट|accounts:अकाउंट्स|invoice:इनवॉइस|bank:बैंक|loan:लोन|salary:सैलरी|job:जॉब|interview:इंटरव्यू|resume:रिज्यूमे|check:चेक,चैक|checking:चेकिंग|start:स्टार्ट|stop:स्टॉप|finish:फिनिश|complete:कंप्लीट|update:अपडेट|updates:अपडेट्स|change:चेंज|changes:चेंजेस|save:सेव|delete:डिलीट|send:सेंड|share:शेयर|upload:अपलोड|download:डाउनलोड|install:इंस्टॉल|connect:कनेक्ट|connected:कनेक्टेड|connection:कनेक्शन|device:डिवाइस|battery:बैटरी|charge:चार्ज|charging:चार्जिंग|charger:चार्जर|mic:माइक,मिक|voice:वॉइस,वोइस,वॉयस|noise:नॉइज,नॉइस|sound:साउंड|audio:ऑडियो|transcription:ट्रांसक्रिप्शन,ट्रांस्क्रिप्शन,ट्रांसलृप्शन|transcript:ट्रांसक्रिप्ट|summary:समरी|summaries:समरीज|test:टेस्ट|testing:टेस्टिंग|computer:कंप्यूटर|laptop:लैपटॉप|screen:स्क्रीन|button:बटन|internet:इंटरनेट|wifi:वाईफाई|bluetooth:ब्लूटूथ|range:रेंज|chip:चिप|pendant:पेंडेंट|feature:फीचर|features:फीचर्स|function:फंक्शन|system:सिस्टम|software:सॉफ्टवेयर|hardware:हार्डवेयर|code:कोड|developer:डेवलपर|password:पासवर्ड|email:ईमेल|mail:मेल|message:मैसेज|messages:मैसेजेस|whatsapp:व्हाट्सएप,वॉट्सऐप,व्हाट्सऐप|instagram:इंस्टाग्राम|facebook:फेसबुक|google:गूगल|youtube:यूट्यूब|number:नंबर|numbers:नंबर्स|list:लिस्ट|file:फाइल,फ़ाइल|files:फाइल्स|folder:फोल्डर|document:डॉक्यूमेंट|photo:फोटो|photos:फोटोज|image:इमेज|link:लिंक|page:पेज|data:डेटा,डाटा|time:टाइम|timing:टाइमिंग|date:डेट|week:वीक|weekend:वीकेंड|month:मंथ|year:ईयर|minute:मिनट|minutes:मिनट्स|second:सेकंड,सेकेंड|hour:आवर|morning:मॉर्निंग|evening:इवनिंग|monday:मंडे|tuesday:ट्यूजडे|wednesday:वेडनेसडे|thursday:थर्सडे|friday:फ्राइडे|saturday:सैटरडे|sunday:स" +
        "ंडे|deadline:डेडलाइन|schedule:शेड्यूल|follow:फॉलो|followup:फॉलोअप|feedback:फीडबैक|approve:अप्रूव|approval:अप्रूवल|final:फाइनल|ready:रेडी|pending:पेंडिंग|urgent:अर्जेंट|important:इंपॉर्टेंट,इम्पोर्टेन्ट|simple:सिंपल|easy:ईजी,ईज़ी|difficult:डिफिकल्ट|possible:पॉसिबल|perfect:परफेक्ट|best:बेस्ट|good:गुड|nice:नाइस|great:ग्रेट|okay:ओके,ओकए|ok:ओक|sorry:सॉरी|thanks:थैंक्स|thank:थैंक|please:प्लीज,प्लीज़|hello:हैलो,हेलो|bye:बाय|yes:यस|sir:सर|madam:मैडम|actually:एक्चुअली,एक्चुली|basically:बेसिकली|exactly:एग्जैक्टली|really:रियली|maybe:मेबी|already:ऑलरेडी|always:ऑलवेज|only:ओनली|also:ऑल्सो|just:जस्ट|but:बट|because:बिकॉज|normal:नॉर्मल|normally:नॉर्मली|regular:रेगुलर|daily:डेली|monthly:मंथली|strategy:स्ट्रेटजी,स्ट्रैटेजी|process:प्रोसेस|quality:क्वालिटी|service:सर्विस|services:सर्विसेज|support:सपोर्ट|contact:कॉन्टैक्ट,कांटेक्ट|contract:कॉन्ट्रैक्ट|agency:एजेंसी|founder:फाउंडर|startup:स्टार्टअप|mentor:मेंटोर,मेंटर|mentors:मेंटोस,मेंटर्स|training:ट्रेनिंग|course:कोर्स|class:क्लास|school:स्कूल|college:कॉलेज|exam:एग्जाम|doctor:डॉक्टर|hospital:हॉस्पिटल|medicine:मेडिसिन|coffee:कॉफी|glass:ग्लास|food:फूड|lunch:लंच|dinner:डिनर|breakfast:ब्रेकफास्ट|water:वाटर|party:पार्टी|movie:मूवी|music:म्यूजिक|game:गेम|ticket:टिकट|train:ट्रेन|flight:फ्लाइट|hotel:होटल|car:कार|bike:बाइक|road:रोड|traffic:ट्रैफिक|parking:पार्किंग|shop:शॉप|shopping:शॉपिंग|store:स्टोर|stock:स्टॉक|size:साइज|color:कलर|quantity:क्वांटिटी|sample:सैंपल|packaging:पैकेजिंग|courier:कूरियर|address:एड्रेस|location:लोकेशन|area:एरिया|city:सिटी|building:बिल्डिंग|room:रूम|table:टेबल|chair:चेयर|light:लाइट|fan:फैन|machine:मशीन|family:फैमिली|friend:फ्रेंड|friends:फ्रेंड्स|life:लाइफ|health:हेल्थ|tension:टेंशन|stress:स्ट्रेस|risk:रिस्क|chance:चांस|option:ऑप्शन|options:ऑप्शंस|point:पॉइंट|points:पॉइंट्स|question:क्वेश्चन|answer:आंसर|example:एग्जांपल,एक्जाम्पल|reason:रीजन|goal:गोल|focus:फोकस|discuss:डिस्कस|discussion:डिस्कशन|decision:डिसीजन|decide:डिसाइड|manage:मैनेज|management:मैनेजमेंट|handle:हैंडल|arrange:अरेंज|book:बुक|booking:बुकिंग|cancel:कैंसिल,कैंसल|confirmed:कंफर्म्ड|track:ट्रैक|tracking:ट्रैकिंग|search:सर्च|type:टाइप|form:फॉर्म|format:फॉर्मेट|version:वर्जन|set:सेट|setup:सेटअप|setting:सेटिंग|settings:सेटिंग्स|model:मॉडल|level:लेवल|step:स्टेप|steps:स्टेप्स|part:पार्ट|line:लाइन|lines:लाइंस|word:वर्ड|language:लैंग्वेज|english:इंग्लिश|hindi:हिंदी,हिन्दी|total:टोटल|average:एवरेज|percent:परसेंट|half:हाफ|full:फुल|double:डबल|extra:एक्स्ट्रा|free:फ्री|paid:पेड|organic:ऑर्गेनिक|ai:एआई|play:प्ले|pause:पॉज|reset:रीसेट|press:प्रेस|box:बॉक्स|wire:वायर|usb:यूएसबी|track:ट्रैक|boring:बोरिंग|try:ट्राई|use:यूज,यूज़|user:यूजर|users:यूजर्स|miss:मिस|wait:वेट|fast:फास्ट|slow:स्लो|next:नेक्स्ट|last:लास्ट|first:फर्स्ट|top:टॉप|high:हाई").split('|').flatMap { p -> p.substringAfter(':').split(',').map { key(it) to p.substringBefore(':') } }.toMap()

    private val mark = Regex("[\\u0900-\\u097F]")
    private fun words(t: String) = t.split(Regex("[\\s,.?!।]+")).filter { it.isNotEmpty() }
    /** Spelling differences that do not change the word: long and short vowels, nasals, dots. */
    private fun key(w: String): String {
        val b = StringBuilder(); val s = java.text.Normalizer.normalize(w, java.text.Normalizer.Form.NFD).replace("\u093C", "")
        var i = 0
        while (i < s.length) { val c = s[i]
            if (c in "नमणङञ" && i + 2 < s.length && s[i + 1] == '\u094D') { b.append('ं'); i += 2; continue }
            b.append(when (c) { 'ँ' -> 'ं'; 'ॉ', 'ौ' -> 'ो'; 'ी' -> 'ि'; 'ू' -> 'ु'; 'ै', 'ॅ' -> 'े'; 'ई' -> 'इ'; 'ऊ' -> 'उ'; 'ऑ', 'औ' -> 'ओ'; 'ऐ' -> 'ए'; 'ष' -> 'श'; else -> c }); i++ }
        return b.toString()
    }

    private fun share(w: List<String>) = if (w.isEmpty()) 0f else w.count { it in hindi }.toFloat() / w.size
    /** Worth asking the English model? h is what the Hindi model heard. */
    fun maybeEnglish(h: String): Boolean { val w = words(h); return w.isNotEmpty() && share(w) < 0.2f }
    /** e is what the English model heard. On Hindi speech it hears next to nothing. */
    fun isEnglish(h: String, e: String, ms: Long): Boolean { val n = words(e).size; val k = words(h).size
        return maybeEnglish(h) && !mark.containsMatchIn(e) && e.none { it.code > 0x24F && it.isLetter() } && n >= 1 && n >= 0.5f * k && n * 1000f / ms >= 0.8f }

    /** Hindi stays as it is. With a good part of English words in it, it is Hinglish and gets English letters. */
    fun write(h: String): String {
        val w = words(h); val n = w.count { key(it) in english }
        if (n == 0 || n < 2 && w.size > 6 || n.toFloat() / w.size < 0.08f) return h
        return h.split(' ').joinToString(" ") { x -> if (!mark.containsMatchIn(x)) x else english[key(x)] ?: roman(x) }
    }

    private val usual = ("है:hai|हैं:hain|चीज:cheez|चीज़:cheez|चीजें:cheezein|लिए:liye|लिये:liye|बाद:baad|साथ:saath|बात:baat|पास:paas|काम:kaam|नाम:naam|हाथ:haath|हमारा:hamara|हमारे:hamare|हमारी:hamari|चाहिए:chahiye|जाए:jaye|जाता:jaata|जाती:jaati|करके:karke|मैंने:maine|हमने:humne|उसने:usne|सकते:sakte|सकता:sakta|सकती:sakti|वाला:wala|वाले:wale|वाली:wali|ऊपर:upar|नीचे:neeche|थोड़ा:thoda|ज्यादा:zyada|ठीक:theek|रहा:raha|रहे:rahe|रही:rahi|पता:pata|मेरा:mera|कुछ:kuch|पूरा:poora|दूसरा:doosra|हूँ:hoon|हूं:hoon|में:mein|मैं:main|नहीं:nahi|और:aur|ये:ye|यह:yeh|वो:wo|वह:woh|क्या:kya|क्यों:kyon|को:ko|की:ki|का:ka|के:ke|से:se|पे:pe|पर:par|ने:ne|तो:to|भी:bhi|ही:hi|हाँ:haan|हां:haan|एक:ek|दो:do|कि:ki|जो:jo|ना:na|हो:ho|था:tha|थे:the|थी:thi|आप:aap|हम:hum|भाई:bhai|यार:yaar|आज:aaj|कल:kal|बहुत:bahut|यहाँ:yahan|यहां:yahan|वहाँ:wahan|वहां:wahan|कहाँ:kahan|कहां:kahan|मुझे:mujhe|नई:nayi|नए:naye|गई:gayi|गए:gaye|अच्छा:achha|सुबह:subah")
        .split('|').associate { it.substringBefore(':') to it.substringAfter(':') }
    private val cons = "क:k|ख:kh|ग:g|घ:gh|ङ:n|च:ch|छ:chh|ज:j|झ:jh|ञ:n|ट:t|ठ:th|ड:d|ढ:dh|ण:n|त:t|थ:th|द:d|ध:dh|न:n|प:p|फ:ph|ब:b|भ:bh|म:m|य:y|र:r|ल:l|व:v|श:sh|ष:sh|स:s|ह:h|ळ:l".split('|').associate { it[0] to it.substring(2) }
    private val vow = "अ:a|आ:aa|इ:i|ई:ee|उ:u|ऊ:oo|ऋ:ri|ए:e|ऐ:ai|ओ:o|औ:au|ऑ:o|ऍ:e".split('|').associate { it[0] to it.substring(2) }
    private val sign = "ा:a|ि:i|ी:i|ु:u|ू:u|ृ:ri|े:e|ै:ai|ो:o|ौ:au|ॉ:o|ॅ:e".split('|').associate { it[0] to it.substring(2) }

    /** Hindi in English letters, the way people type it. */
    fun roman(word: String): String {
        usual[word]?.let { return it }
        val s = java.text.Normalizer.normalize(word, java.text.Normalizer.Form.NFD)
        val c = mutableListOf<String>(); val v = mutableListOf<String>() // sounds: consonant, then its vowel; "?" = the silent-or-not a
        var i = 0
        while (i < s.length) { val x = s[i++]
            when {
                x in cons -> { var k = cons[x]!!; if (i < s.length && s[i] == '\u093C') { i++; k = when (x) { 'ज' -> "z"; 'फ' -> "f"; 'ड' -> "d"; 'ढ' -> "dh"; else -> k } }
                    c += k; if (i < s.length && s[i] in sign) v += sign[s[i++]]!! else if (i < s.length && s[i] == '\u094D') { i++; v += "" } else v += "?" }
                x in vow -> { c += ""; v += vow[x]!! }
                x == 'ं' || x == 'ँ' -> if (v.isNotEmpty()) { if (v.last() == "?") v[v.size - 1] = "a"; c += "n"; v += "" }
                x in sign || x == '\u094D' || x == '\u093C' || x == 'ः' || x == '\u200D' || x == '\u200C' -> {}
                else -> { c += x.toString(); v += "" }
            }
        }
        // The a at the end is silent, and so is one between two sounded syllables: करना = karna
        if (v.size > 1 && v.last() == "?") v[v.size - 1] = ""
        for (k in v.size - 2 downTo 1) if (v[k] == "?" && v[k - 1] != "" && v[k + 1] != "" && v[k + 1] != "?" ) v[k] = ""
        return c.indices.joinToString("") { c[it] + if (v[it] == "?") "a" else v[it] }
    }
}
