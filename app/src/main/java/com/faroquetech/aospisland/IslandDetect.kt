// Smart-notification detection, ported to Kotlin from sampple-korea/dynamicisland (MIT license),
// which itself follows LiveBridge's detectors. The approach: trigger words, candidate patterns,
// scoring by distance to the trigger, penalties for phone numbers, prices, dates and order numbers.

package com.faroquetech.aospisland

import android.app.Notification
import java.util.Locale
import java.util.regex.Pattern

/** The readable text of a notification, gathered the same way for every detector. */
object NotifText {
    /** Every distinct text field, including all messages of a conversation. */
    fun parts(n: Notification): List<String> {
        val out = LinkedHashSet<String>()
        val e = n.extras ?: return emptyList()
        fun add(v: CharSequence?) {
            val s = v?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            if (s.isNotEmpty()) out.add(s)
        }
        add(e.getCharSequence(Notification.EXTRA_TITLE))
        add(e.getCharSequence(Notification.EXTRA_TITLE_BIG))
        add(e.getCharSequence(Notification.EXTRA_TEXT))
        add(e.getCharSequence(Notification.EXTRA_BIG_TEXT))
        add(e.getCharSequence(Notification.EXTRA_SUB_TEXT))
        add(e.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        add(e.getCharSequence(Notification.EXTRA_INFO_TEXT))
        add(n.tickerText)
        e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { add(it) }
        try {
            val raw = e.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (raw != null) {
                val bundles = raw.filterIsInstance<android.os.Bundle>().toTypedArray()
                if (bundles.isNotEmpty()) {
                    Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles)
                        .forEach { add(it.text) }
                }
            }
        } catch (_: Throwable) {
            // a malformed message bundle just contributes nothing
        }
        return out.toList()
    }

    /** The visible texts joined into one line, the way people read the notification. */
    fun joined(n: Notification): String = parts(n).joinToString(" ").replace(Regex("\\s+"), " ").trim()
}

/**
 * Finds a verification / one-time code in the text of a notification. Scores candidates by how the
 * text introduces them ("code is 482913") and how close they stand to a code word, and rejects
 * phone numbers, prices, dates and order numbers.
 */
object OtpDetector {
    private const val MIN_DIGITS = 4
    private const val MAX_DIGITS = 8
    /** Texts longer than this are held to the stricter reach below. */
    private const val LONG_TEXT = 500
    private const val LONG_TEXT_REACH = 60

    // scoring: the higher the score, the more likely the candidate is the code
    private const val INTRODUCED_BONUS = 400
    private const val CLOSENESS_RANGE = 220
    /** A number not introduced by a code word must stand within this many characters of one. */
    private const val MAX_TRIGGER_DISTANCE = 40
    private const val SEPARATED_BONUS = 12
    private const val PREFERRED_LENGTH = 8
    private const val SHORTER_CODE_BONUS = 3

    private val STRONG_TRIGGERS = arrayOf(
        "otp", "one-time password", "one time password", "verification", "verification code", "verify code",
        "code verification", "confirmation code", "confirm code", "authentication code", "authorization code",
        "security code", "sign in code", "signin code", "login verification code", "login code", "account code",
        "payment code", "passcode", "password", "2fa", "auth code", "sms code", "validation code")

    // "code" is not a verification code when it is a postal, area, promo or similar code
    private const val NOT_A_CODE_KIND = "(?<!postal )(?<!zip )(?<!area )(?<!country )(?<!promo )(?<!coupon )" +
        "(?<!discount )(?<!referral )(?<!invite )(?<!tracking )(?<!error )(?<!status )"
    private const val TRIGGER_WORDS =
        "(?:$NOT_A_CODE_KIND\\bcode\\b|\\botp\\b|\\bpasscode\\b|\\bpassword\\b|\\bpin\\b)"
    // a few non-digit characters may stand between the word and the number: "code is 482913", "Code is: 482913"
    private val LOOSE_TRIGGER: Pattern =
        Pattern.compile(TRIGGER_WORDS + "[^\\d\\n#]{0,12}?\\d(?:[\\s-]?\\d){3,7}(?![\\d*_])", Pattern.CASE_INSENSITIVE)

    private val CODE_PATTERNS = listOf(
        // introduced by a code word (index 0: the only pattern exempt from the closeness requirement)
        Pattern.compile("(?:$TRIGGER_WORDS)[^\\d\\n|]{0,80}(\\d(?:[\\s-]?\\d){3,7})(?!\\d)", Pattern.CASE_INSENSITIVE),
        // standalone numbers: after a space or an opening bracket/quote, e.g. "[482913]"
        Pattern.compile("(?<![^\\s\\[(<{\"'\u300c\u300e:])(\\d{4,8})(?!\\d)"),
        Pattern.compile("(?<![^\\s\\[(<{\"'\u300c\u300e:])(\\d(?:[\\s-]?\\d){3,7})(?!\\d)"),
        Pattern.compile("(?<!\\S)([A-Z0-9]{4,8})(?!\\w)"),
        // "G-482913": the digits follow a short letter prefix and a dash
        Pattern.compile("(?<![A-Za-z0-9])[A-Za-z]{1,3}-(\\d{4,8})(?!\\d)"))

    private val MONEY: Pattern = Pattern.compile(
        "(\\u20bd|\\$|\u20ac|\uffe5|\u00a5|\u20a9|\\b(?:rub|usd|eur|price|total|amount)\\b|(?<=\\d)\\s*usd\\b|\\bkrw\\b)",
        Pattern.CASE_INSENSITIVE)
    /** A currency written right against the number itself: "\u20a9 15,000", "$12", "15000 won". */
    private val MONEY_SUFFIX: Pattern = Pattern.compile("^(?:\\u20a9|\u20ac|\\$|usd|krw|won)", Pattern.CASE_INSENSITIVE)
    private val MONEY_PREFIX: Pattern = Pattern.compile("(?:\\u20a9|\\$|\u20ac|\uffe5|\u00a5|usd|krw)\\s?$", Pattern.CASE_INSENSITIVE)
    private val DATE: Pattern = Pattern.compile("(?:19|20)\\d{2}[-./]\\d{1,2}[-./]\\d{1,2}")
    private val PHONE_SHAPE: Pattern = Pattern.compile("(?:\\d{2,4}[-.]\\d{3,4}[-.]\\d{3,4})")
    private val ORDER_HINTS = arrayOf("order", "delivery", "receipt", "invoice", "transaction", "tracking")
    /** Words that put a number in an address or a bank account, not in a code. */
    private val ADDRESS: Pattern = Pattern.compile(
        "\\b(?:street|suite|avenue|road|zip|postal|floor|apt)\\b", Pattern.CASE_INSENSITIVE)
    private val PHONE_MARKER: Pattern = Pattern.compile(
        "(?:phone|mobile|telephone|tel\\.?|whatsapp|\u260e)", Pattern.CASE_INSENSITIVE)
    private val AD_MARKER: Pattern = Pattern.compile("[(\\[]\\s*(?:ad|advert|advertisement)\\s*[)\\]]", Pattern.CASE_INSENSITIVE)

    /** A detected code: letters and digits; [display] adds the grouping. */
    class Match(val code: String) {
        /** 482913 -> "482 913": easier to read and to type. */
        fun display(): String {
            val n = code.length
            if (n == 6 && code.all { it.isDigit() }) return code.substring(0, 3) + " " + code.substring(3)
            if (n == 8 && code.all { it.isDigit() }) return code.substring(0, 4) + " " + code.substring(4)
            return code
        }
    }

    private class Candidate(val code: String, val start: Int, val score: Int)

    /** The most likely verification code in the text, or null when it holds none (or is an advert). */
    fun detect(combinedText: String?): Match? {
        if (combinedText.isNullOrBlank()) return null
        val text = combinedText
        val lower = text.lowercase(Locale.ROOT)
        if (AD_MARKER.matcher(text).find()) return null
        var strong = false
        for (trigger in STRONG_TRIGGERS) if (lower.contains(trigger)) { strong = true; break }
        val loose = LOOSE_TRIGGER.matcher(lower).find()
        if (!strong && !loose) return null
        if (!strong && looksLikeOrderContext(lower)) return null

        val triggers = triggerRanges(lower)
        val candidates = HashMap<String, Candidate>()
        val found = ArrayList<java.util.regex.MatchResult>()
        val foundIndex = ArrayList<Int>()
        for ((patternIndex, p) in CODE_PATTERNS.withIndex()) {
            val m = p.matcher(text)
            while (m.find()) { found.add(m.toMatchResult()); foundIndex.add(patternIndex) }
        }
        for (f in found.indices) {
            val patternIndex = foundIndex[f]
            val m = found[f]
            val grouped = m.groupCount() >= 1 && m.group(1) != null
            val raw = if (grouped) m.group(1)!! else m.group()
            val start = if (grouped) m.start(1) else m.start()
            val matchStart = m.start()
            val end = if (grouped) m.end(1) else m.end()
            val digits = StringBuilder()
            for (c in raw) if (c.isLetterOrDigit()) digits.append(c)
            if (digits.length < MIN_DIGITS || digits.length > MAX_DIGITS || raw.none { it.isDigit() }) continue
            if (!hasTokenBoundaries(text, start, end)) continue
            // a number the text calls the code is only a price when a currency is written right on it;
            // any other number is a price when a money word is close by
            if (if (patternIndex == 0) attachedMoney(lower, start, end) else window(lower, start, end, 18, MONEY)) continue
            if (dateOrPhone(text, start, end)) continue
            if (patternIndex != 0 && window(lower, start, end, 24, ADDRESS)) continue
            // in a long text (an e-mail, a channel post) a code stands right behind its word, not a sentence away
            if (patternIndex == 0 && text.length > LONG_TEXT && start - matchStart > LONG_TEXT_REACH) continue
            if (!strong && looksLikeOrderContext(around(lower, start, end, 24))) continue
            val c = Candidate(digits.toString(), start, score(lower, raw, start, end, matchStart, patternIndex, triggers))
            val previous = candidates[c.code]
            if (previous == null || c.score > previous.score) candidates[c.code] = c
        }
        var best: Candidate? = null
        for (c in candidates.values) {
            if (best == null || c.score > best.score || (c.score == best.score && c.start < best.start)) best = c
        }
        if (best == null || best.score <= 0) return null
        return Match(best.code)
    }

    /** {start, last index} of every trigger word in the (lower-cased) text. */
    private fun triggerRanges(lower: String): List<IntArray> {
        val ranges = ArrayList<IntArray>()
        for (trigger in STRONG_TRIGGERS) {
            var at = lower.indexOf(trigger)
            while (at >= 0) {
                ranges.add(intArrayOf(at, at + trigger.length - 1))
                at = lower.indexOf(trigger, at + trigger.length)
            }
        }
        val m = LOOSE_TRIGGER.matcher(lower)
        while (m.find()) ranges.add(intArrayOf(m.start(), m.end() - 1))
        return ranges
    }

    /** Score of one candidate, or -1 when it must not be offered (far from any trigger, or a phone number). */
    private fun score(lower: String, raw: String, start: Int, end: Int, matchStart: Int, patternIndex: Int, triggers: List<IntArray>): Int {
        var s = if (patternIndex == 0) INTRODUCED_BONUS else 0
        var nearest = Int.MAX_VALUE
        for (r in triggers) {
            val d = when {
                end <= r[0] -> r[0] - end
                start > r[1] -> start - r[1] - 1
                else -> 0
            }
            if (d < nearest) nearest = d
        }
        if (patternIndex != 0 && nearest > MAX_TRIGGER_DISTANCE) return -1
        if (nearest != Int.MAX_VALUE) s += CLOSENESS_RANGE - minOf(nearest, CLOSENESS_RANGE)
        var separated = false
        var digitCount = 0
        for (c in raw) {
            if (c == '-' || c.isWhitespace()) separated = true
            if (c.isDigit()) digitCount++
        }
        if (separated) s += SEPARATED_BONUS
        s += (PREFERRED_LENGTH - digitCount) * SHORTER_CODE_BONUS
        if (likelyPhone(lower, start, matchStart, patternIndex)) return -1
        return s
    }

    private fun likelyPhone(lower: String, start: Int, matchStart: Int, patternIndex: Int): Boolean {
        // a number reached from the trigger word is judged by what stands between the two only
        val context = if (patternIndex == 0) lower.substring(matchStart, start) else around(lower, start, start, 28)
        val marker = PHONE_MARKER.matcher(context).find()
        val international = lower.substring(maxOf(0, start - 3), start).indexOf('+') >= 0
        return marker || international
    }

    private fun attachedMoney(lower: String, start: Int, end: Int): Boolean {
        val after = lower.substring(end, minOf(lower.length, end + 4))
        val before = lower.substring(maxOf(0, start - 5), start)
        return MONEY_SUFFIX.matcher(after).find() || MONEY_PREFIX.matcher(before).find()
    }

    /** The whole number the candidate belongs to (digits with - . / between them) is a date or a phone number. */
    private fun dateOrPhone(text: String, start: Int, end: Int): Boolean {
        var a = start
        while (a > 0 && isNumberChar(text, a - 1)) a--
        var b = end
        while (b < text.length && isNumberChar(text, b)) b++
        val token = text.substring(a, b).replace(Regex("^[-./]+|[-./]+$"), "")
        return DATE.matcher(token).matches() || PHONE_SHAPE.matcher(token).matches()
    }

    private fun isNumberChar(text: String, i: Int): Boolean {
        val c = text[i]
        if (c.isDigit()) return true
        // a separator only counts when a digit stands on both sides of it
        return (c == '-' || c == '.' || c == '/') && i > 0 && i + 1 < text.length &&
            text[i - 1].isDigit() && text[i + 1].isDigit()
    }

    private fun looksLikeOrderContext(lower: String): Boolean = ORDER_HINTS.any { lower.contains(it) }

    private fun around(text: String, start: Int, end: Int, radius: Int): String =
        text.substring(maxOf(0, start - radius), minOf(text.length, end + radius))

    private fun window(text: String, start: Int, end: Int, radius: Int, p: Pattern): Boolean =
        p.matcher(around(text, start, end, radius)).find()

    private fun hasTokenBoundaries(text: String, start: Int, end: Int): Boolean {
        // "0015_2" is a survey number, "3333**" a masked account number, "#14613" an issue number
        val leftOk = start == 0 || (!asciiAlnum(text[start - 1]) && text[start - 1] != '#' && text[start - 1] != '_')
        val rightOk = end >= text.length || (!asciiAlnum(text[end]) && text[end] != '_' && text[end] != '*')
        return leftOk && rightOk
    }

    private fun asciiAlnum(c: Char): Boolean = c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z'
}

/**
 * A percentage that only appears in the text of a notification ("Downloading update 73%") rather than
 * in its progress fields, or a "12.4 MB / 40 MB" pair. The number must have a progress word nearby and
 * no discount / weather / battery style word.
 */
object TextProgress {
    // "12.5%" / "42,0 %": the decimals belong to the number
    private val PERCENT: Pattern = Pattern.compile("(?<![\\d.,])(\\d{1,3}(?:[.,]\\d+)?)\\s*%")
    private val INCLUDE: Pattern = Pattern.compile(
        "(remaining|left\\b|progress|completed|completing|downloading|downloaded|uploading|updating|installing|" +
            "sync(?:ing)?|processing|processed|render(?:ing)?|encoding|decoding|copying|copied|transferring|" +
            "restoring|extracting|importing|exporting|backing\\s+up|securing|optimi[sz]ing|cleaning|scanning)",
        Pattern.CASE_INSENSITIVE)
    private val EXCLUDE: Pattern = Pattern.compile(
        "(discount|promo|coupon|sale|cashback|off\\b|bonus|save|deal|special\\s+offer|limited\\s+time|" +
            "humidity|weather|temperature|pressure|precip|commission|fee\\b|tax\\b|apr\\b|battery|charging|" +
            "likes|views|rating|discounted|voucher|reward|cash\\s+back)",
        Pattern.CASE_INSENSITIVE)

    /** "12.4 MB / 40 MB", "6.7G/15.6G": how much of how much is done. */
    private val SIZES: Pattern = Pattern.compile(
        "(?<![\\d.,])(\\d{1,6}(?:[.,]\\d+)?)\\s*([kmgt](?:i?b)?|b)?\\s*/\\s*(\\d{1,6}(?:[.,]\\d+)?)\\s*([kmgt](?:i?b)?|b)(?![a-z])",
        Pattern.CASE_INSENSITIVE)

    private val REMAINING = "(?:remaining\\b|left\\b)"
    private val REMAINING_AFTER: Pattern = Pattern.compile("^\\s*$REMAINING")
    private val REMAINING_BEFORE: Pattern = Pattern.compile("$REMAINING\\s*[:\uff1a]?\\s*$")

    private const val WINDOW = 80

    private fun unit(prefix: String?): Double {
        val c = prefix?.lowercase(Locale.ROOT)?.firstOrNull() ?: 'b'
        return when (c) {
            'k' -> 1024.0
            'm' -> 1024.0 * 1024.0
            'g' -> 1024.0 * 1024.0 * 1024.0
            't' -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }
    }

    private fun context(text: String, start: Int, end: Int): String =
        text.substring(maxOf(0, start - WINDOW), minOf(text.length, end + WINDOW)).lowercase(Locale.ROOT)

    private fun allowed(ctx: String): Boolean = INCLUDE.matcher(ctx).find() && !EXCLUDE.matcher(ctx).find()

    private fun detectSizes(text: String): Int {
        val m = SIZES.matcher(text)
        while (m.find()) {
            val done = try { m.group(1).replace(',', '.').toDouble() * unit(m.group(2) ?: m.group(4)) } catch (_: Throwable) { continue }
            val total = try { m.group(3).replace(',', '.').toDouble() * unit(m.group(4)) } catch (_: Throwable) { continue }
            if (total <= 0 || done > total) continue
            if (!allowed(context(text, m.start(), m.end()))) continue
            return Math.round(100.0 * done / total).toInt()
        }
        return -1
    }

    /** @return 0..100, or -1 when the text carries no progress. */
    fun detect(text: String?): Int {
        if (text.isNullOrEmpty()) return -1
        val bySize = detectSizes(text)
        if (bySize >= 0) return bySize
        val m = PERCENT.matcher(text)
        while (m.find()) {
            val value = try { Math.round(m.group(1).replace(',', '.').toFloat()) } catch (_: Throwable) { continue }
            if (value < 0 || value > 100) continue
            if (!allowed(context(text, m.start(), m.end()))) continue
            val after = text.substring(m.end(), minOf(text.length, m.end() + 32)).lowercase(Locale.ROOT)
            val before = text.substring(maxOf(0, m.start() - 32), m.start()).lowercase(Locale.ROOT)
            val isRemaining = REMAINING_AFTER.matcher(after).find() || REMAINING_BEFORE.matcher(before).find()
            return if (isRemaining) 100 - value else value
        }
        return -1
    }
}
