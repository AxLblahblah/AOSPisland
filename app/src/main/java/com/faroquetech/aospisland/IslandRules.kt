// Stage cards from rule files: a delivery ("rider is on the way"), a taxi ride, a route, a device
// that connects. The words and patterns come from the rule data in [ISLAND_RULES_JSON], so new apps
// and languages are added by changing that file, not the code. Each matching notification becomes one
// card whose progress is the stage reached.
//
// Ported to Kotlin from sampple-korea/dynamicisland (MIT license): RuleDictionary + the matching half
// of RuleSource. The shipped rule file is their builtin-en.json verbatim (LiveBridge dictionary format).

package com.faroquetech.aospisland

import org.json.JSONObject
import java.util.Locale
import java.util.regex.Pattern

object IslandRules {
    private const val MAX_STAGE = 9

    /** One stage of a rule: the pattern that tells the notification is in that stage. */
    class Signal(val stage: Int, val re: Pattern, val percentGroup: Int)

    /** A staged process the notifications of some apps report on. */
    class SmartRule(
        val id: String,
        val maxStage: Int,
        val packageHints: List<String>,
        val textTriggers: List<String>,
        val excludePatterns: List<Pattern>,
        /** Highest stage first, so a text that mentions both "arrived" and "ordered" reports the later stage. */
        val signals: List<Signal>,
        val labels: Map<Int, String>,
    ) {
        fun isRelevant(pkgLower: String, textLower: String): Boolean =
            packageHints.any { pkgLower.contains(it) } || textTriggers.any { textLower.contains(it) }

        fun isExcluded(text: String): Boolean = excludePatterns.any { it.matcher(text).find() }

        /** What a text reports about this rule: the stage, and a percentage when the matching signal carries one (else -1). */
        fun read(text: String): Reading? {
            for (s in signals) {
                val m = s.re.matcher(text)
                if (!m.find()) continue
                var percent = -1f
                if (s.percentGroup in 1..m.groupCount()) {
                    val g = m.group(s.percentGroup)
                    if (g != null) {
                        percent = try { g.replace(',', '.').toFloat().coerceIn(0f, 100f) / 100f } catch (_: Throwable) { -1f }
                    }
                }
                return Reading(s.stage, percent)
            }
            return null
        }
    }

    class Reading(val stage: Int, val percent: Float)

    /** A rule that applies to a text, with what the text says about it. */
    class Hit(val rule: SmartRule, val stage: Int, val percent: Float, val distance: String?)

    @Volatile private var loaded = false
    private val ruleList = ArrayList<SmartRule>()
    private val blockedPackages = HashSet<String>()
    private var navDistance: Pattern? = null

    private fun optPattern(source: String): Pattern? {
        if (source.isBlank()) return null
        return try { Pattern.compile(source) } catch (_: Throwable) { null }
    }

    private fun words(item: JSONObject, key: String): List<String> {
        val arr = item.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val w = arr.optString(i).trim().lowercase(Locale.ROOT)
            if (w.isNotEmpty()) out.add(w)
        }
        return out
    }

    private fun patterns(item: JSONObject, key: String): List<Pattern> {
        val arr = item.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<Pattern>()
        for (i in 0 until arr.length()) optPattern(arr.optString(i))?.let { out.add(it) }
        return out
    }

    private fun ensure() {
        if (loaded) return
        synchronized(ruleList) {
            if (loaded) return
            try {
                val root = JSONObject(ISLAND_RULES_JSON)
                navDistance = optPattern(root.optString("navigation_distance_pattern", ""))
                root.optJSONArray("blocked_source_packages")?.let { arr ->
                    for (i in 0 until arr.length()) blockedPackages.add(arr.optString(i).lowercase(Locale.ROOT))
                }
                val labelsRoot = root.optJSONObject("status_labels")
                val arr = root.optJSONArray("smart_rules")
                if (arr != null) for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id").trim()
                    if (id.isEmpty()) continue
                    val sigs = ArrayList<Signal>()
                    item.optJSONArray("signals")?.let { sarr ->
                        for (s in 0 until sarr.length()) {
                            val so = sarr.optJSONObject(s) ?: continue
                            val rx = optPattern(so.optString("pattern")) ?: continue
                            sigs.add(Signal(so.optInt("stage", 0).coerceIn(0, MAX_STAGE), rx, so.optInt("percent_group", 0)))
                        }
                    }
                    val sorted = sigs.sortedByDescending { it.stage }
                    val maxStage = maxOf(item.optInt("max_stage", 1), sorted.maxOfOrNull { it.stage } ?: 1).coerceIn(1, MAX_STAGE)
                    val labels = HashMap<Int, String>()
                    labelsRoot?.optJSONObject(id)?.optJSONObject("en")?.let { stages ->
                        val keys = stages.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val n = k.trim().toIntOrNull() ?: continue
                            val text = stages.optString(k).trim()
                            if (text.isNotEmpty()) labels[n] = text
                        }
                    }
                    ruleList.add(SmartRule(id, maxStage, words(item, "package_hints"), words(item, "text_triggers"),
                        patterns(item, "exclude_patterns"), sorted, labels))
                }
            } catch (_: Throwable) {
                // a malformed rule file just means no stage cards
            }
            loaded = true
        }
    }

    /**
     * The first rule that applies to a notification of [pkgLower] with this text, or null. Mail, chat
     * and social apps that word everything like a delivery are refused via the file's blocked list.
     */
    fun firstHit(pkgLower: String, originalText: String): Hit? {
        ensure()
        if (ruleList.isEmpty() || originalText.isBlank()) return null
        if (blockedPackages.contains(pkgLower)) return null
        val text = originalText.lowercase(Locale.ROOT)
        if (text.isBlank()) return null
        for (rule in ruleList) {
            if (!rule.isRelevant(pkgLower, text) || rule.isExcluded(text)) continue
            val reading = rule.read(text) ?: continue
            val distance = if (rule.id == "navigation") {
                val m = navDistance?.matcher(text)
                if (m != null && m.find()) m.group() else null
            } else null
            return Hit(rule, reading.stage, reading.percent, distance)
        }
        return null
    }

    /** The status text of a stage in English, or null. */
    fun statusText(ruleId: String, stage: Int): String? {
        ensure()
        return ruleList.firstOrNull { it.id == ruleId }?.labels?.get(stage)
    }
}
