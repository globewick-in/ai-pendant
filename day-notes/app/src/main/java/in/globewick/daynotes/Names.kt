package `in`.globewick.daynotes

/** Finds likely names by how people are addressed, and checks the model's names against what was really said. */
object Names {
    private val after = setOf("सर", "जी", "भाई", "भैया", "मैम", "मैडम", "दीदी", "साहब", "sir", "ji", "bhai", "bhaiya", "mam", "maam", "madam", "didi", "sahab")
    private val before = setOf("हेलो", "हैलो", "हाय", "हाई", "नमस्ते", "नमस्कार", "मॉर्निंग", "इवनिंग", "आफ्टरनून", "hello", "helo", "hi", "hey", "namaste", "namaskar", "morning", "evening", "afternoon")
    // Ordinary words that often sit next to those
    private val common = ("हां हाँ हा जी नहीं ठीक है हैं ओके अच्छा बस तो और यू थैंक हेलो हैलो सर भाई मैम मैडम क्या कैसे आप मैं मेरे अरे यार गुड मॉर्निंग इवनिंग आफ्टरनून नमस्ते बिल्कुल सही ये वो यह वह की के का को से में पे पर भी ही " +
        "आवाज आवाज़ करना करने करनी कराना करो कर करें सुनिए सुनो बोलिए बोलो बताइए बताओ देखिए देखो सुबह शाम हूं हूँ था थी थे हो गया गए गई कौन कहां कब क्यों कुछ सब हम तुम वाले वाला एक दो चलो चलिए थोड़ा काम बात लेकिन मगर इधर उधर अभी आज कल फिर मतलब " +
        "awaaz awaaj aawaz suniye suno boliye bolo bataiye batao dekhiye dekho chalo chaliye kaun kahan kab kyun kuch sab hum tum abhi aaj kal phir matlab hu hoon tha thi the can please is are yeah right so and we my this that " +
        "haan han ha ji nahi theek thik hai hain ok okay acha accha bas to toh aur you thank thanks hello hi hey sir bhai mam madam kya kaise kaisa aap main mere are arey yaar good morning evening afternoon bilkul sahi ye yeh wo woh ki ke ka ko se mein me pe par bhi hi yes no how what there i the").split(' ').map { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFD) }.toSet()
    private val known by lazy { ("Aarav Aarti Abhay Abhijeet Abhinav Abhishek Aditi Aditya Ajay Ajit Akansha Akash Akshay Alok Aman Amar Amit Amrita Anand Ananya Anil Anish Anita Anjali Ankit Ankita Ankur Anmol Anshul Anuj Anupam Anuradha Anurag Arjun Arnav Arpit Arun Aruna Arvind Aryan Ashish Ashok Ashwin Asif Atul Avinash Ayush Ayushi Babita Balram Bhanu Bharat Bharti Bhavesh Bhavna Bhupendra Chandan Chetan Chirag Daksh Danish Deepak Deepika Deepti Devansh Devendra Dharmendra Dheeraj Dhruv Dinesh Divya Divyansh Faisal Farhan Gajendra Ganesh Garima Gaurav Gautam Geeta Gopal Govind Gunjan Gurpreet Hardik Harish Harpreet Harsh Harshit Harshita Hemant Hitesh Himanshu Hritik Imran Irfan Ishaan Ishita Jagdish Jatin Jaya Jayesh Jitendra Jyoti Kajal Kapil Karan Kartik Kavita Kavya Ketan Khushboo Khushi Kiran Kishore Komal Krishna Kritika Kuldeep Kunal Kushal Lakshya Lalit Lokesh Madhav Madhu Madhuri Mahendra Mahesh Mahima Manav Manish Manisha Manoj Mansi Mayank Meena Meenakshi Megha Mehul Mohan Mohit Monika Mukesh Mukul Muskan Naman Nandini Narendra Naresh Naveen Neeraj Neeta Neha Nidhi Nikhil Nikita Nilesh Nisha Nishant Nitesh Nitin Omkar Palak Pallavi Pankaj Parul Payal Piyush Pooja Poonam Pradeep Prachi Prakash Pranav Prashant Prateek Pratibha Praveen Preeti Prerna Prince Priya Priyanka Puneet Rachna Radha Raghav Rahul Rajat Rajeev Rajendra Rajesh Rajni Raju Rakesh Rakhi Ramesh Ranjit Rashmi Raveena Ravi Ravindra Reena Rekha Renu Riddhi Rishabh Rishi Ritesh Ritika Ritu Riya Rohan Rohini Rohit Ruchi Rupesh Sachin Sagar Sahil Sakshi Salman Sameer Sandeep Sangeeta Sanjana Sanjay Sanjeev Santosh Sarita Satish Satyam Saurabh Savita Seema Shalini Shankar Sharad Shashank Shikha Shilpa Shivam Shivani Shraddha Shreya Shruti Shubham Shweta Siddharth Simran Smriti Sneha Sonali Sonam Sonia Sonu Subhash Sudhir Sujata Sumit Sunil Sunita Suraj Surbhi Surendra Suresh Sushil Sushma Swati Tanisha Tanishka Tanmay Tanu Tanvi Tarun Tushar Tejas Udit Umesh Urvashi Utkarsh Vaibhav Vandana Vansh Varsha Varun Vedant Vibha Vidya Vijay Vikas Vikram Vikrant Vimal Vinay Vineet Vinod Vipin Vipul Virendra Vishal Vishnu Vivek Yash Yashika Yogesh Yogita Yuvraj Zoya")
        .split(' ').associateBy { spelling(it) } }

    /** Spelling without "a" and with long vowels shortened, so "Deepak" and "दीपक" match but "Suresh" and "Sarish" do not. */
    fun spelling(word: String): String {
        val b = StringBuilder()
        if (word.any { it in '\u0900'..'\u097F' }) java.text.Normalizer.normalize(word, java.text.Normalizer.Form.NFD).forEachIndexed { i, c ->
            b.append(when (c) { 'अ', 'आ' -> if (i == 0) "a" else ""; 'इ', 'ई', 'ि', 'ी' -> "i"; 'उ', 'ऊ', 'ु', 'ू' -> "u"; 'ए', 'ऐ', 'े', 'ै' -> "e"; 'ओ', 'औ', 'ो', 'ौ' -> "o"; 'ृ', 'ऋ' -> "ri"; 'य' -> "y"; 'श', 'ष' -> "$"; else -> hindi[c] ?: "" })
        } else {
            var s = word.lowercase()
            for ((x, y) in listOf("ee" to "i", "oo" to "u", "au" to "o", "ai" to "e", "aa" to "a", "x" to "k$", "sh" to "$", "chh" to "c", "ch" to "c", "ph" to "p", "th" to "t", "dh" to "d", "bh" to "b", "gh" to "g", "kh" to "k", "jh" to "j", "f" to "p", "w" to "v", "z" to "j", "q" to "k", "ck" to "k")) s = s.replace(x, y)
            s.forEachIndexed { i, c -> if (c != 'a' || i == 0) b.append(c) }
        }
        return b.toString().replace(Regex("(.)\\1+"), "$1")
    }

    private fun words(t: String) = Regex("[\\p{L}\\p{M}]+").findAll(java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFD)).map { it.value }.toList()

    /** Line number (from 1) and word, in the order heard. */
    fun likely(lines: List<Line>): List<Pair<Int, String>> {
        val out = LinkedHashMap<String, Int>()
        lines.forEachIndexed { i, l ->
            val w = words(l.text)
            for (k in w.indices) {
                if (w[k].length < 2 || w[k].lowercase() in common) continue
                if ((spelling(w[k]).length >= 3 && spelling(w[k]) in known) || w.getOrNull(k + 1)?.lowercase() in after || w.getOrNull(k - 1)?.lowercase() in before) out.putIfAbsent(w[k], i + 1)
            }
        }
        return out.entries.map { it.value to it.key }.take(30)
    }

    /** Names from the built-in list that were said, in English letters. */
    fun sure(lines: List<Line>): List<String> = lines.flatMap { words(it.text) }.filter { it.lowercase() !in common }.mapNotNull { w -> spelling(w).takeIf { it.length >= 3 }?.let { known[it] } }.distinct()

    private val hindi = mapOf('क' to "k", 'ख' to "k", 'ग' to "g", 'घ' to "g", 'ङ' to "n", 'च' to "c", 'छ' to "c", 'ज' to "j", 'झ' to "j", 'ञ' to "n", 'ट' to "t", 'ठ' to "t", 'ड' to "d", 'ढ' to "d", 'ण' to "n",
        'त' to "t", 'थ' to "t", 'द' to "d", 'ध' to "d", 'न' to "n", 'प' to "p", 'फ' to "p", 'ब' to "b", 'भ' to "b", 'म' to "m", 'य' to "", 'र' to "r", 'ल' to "l", 'व' to "v", 'श' to "s", 'ष' to "s", 'स' to "s", 'ह' to "h", 'ळ' to "l", 'ं' to "n", 'ँ' to "n")
    private const val VOWELS = "अआइईउऊऋएऐओऔऑऍ"

    /** The consonants only, so "Deepak" and "दीपक" come out the same. */
    fun sound(word: String): String {
        val b = StringBuilder()
        if (word.any { it in '\u0900'..'\u097F' }) {
            word.forEachIndexed { i, c -> if (i == 0 && c in VOWELS) b.append('a') else b.append(hindi[c] ?: "") }
        } else {
            var s = word.lowercase()
            for ((x, y) in listOf("ksh" to "ks", "x" to "ks", "chh" to "c", "ch" to "c", "sh" to "s", "ph" to "p", "th" to "t", "dh" to "d", "bh" to "b", "gh" to "g", "kh" to "k", "jh" to "j", "f" to "p", "w" to "v", "z" to "j", "q" to "k", "ck" to "k")) s = s.replace(x, y)
            s.forEachIndexed { i, c -> if (c in "aeiouy") { if (i == 0 && c != 'y') b.append('a') } else if (c in 'a'..'z') b.append(c) }
        }
        return b.toString().replace(Regex("(.)\\1+"), "$1")
    }

    /** One list of names, each person once. */
    fun join(l: List<String>) = l.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { sound(it) }.joinToString(", ")

    private fun oneOff(a: String, b: String): Boolean {
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0; while (i < a.length && i < b.length && a[i] == b[i]) i++
        var j = 0; while (j < a.length - i && j < b.length - i && a[a.length - 1 - j] == b[b.length - 1 - j]) j++
        return maxOf(a.length, b.length) - i - j <= 1
    }

    /** True if some word in the conversation sounds like this name. */
    fun heard(name: String, lines: List<Line>): Boolean {
        if (name.lowercase().trim() in setOf("me", "other", "others", "sir", "madam", "speaker", "owner")) return false
        val want = sound(name.trim().substringBefore(' ')); if (want.isEmpty()) return false
        return lines.any { l -> words(l.text).any { w -> w.lowercase() !in common && sound(w).let { it == want || (want.length >= 4 && it.length >= 4 && it[0] == want[0] && oneOff(it, want)) } } }
    }
}
