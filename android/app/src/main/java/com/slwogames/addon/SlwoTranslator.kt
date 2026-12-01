package com.slwogames.addon

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class SlwoTranslator {
    private val mlkit = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
    )
    private val http = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    // Exact & fuzzy meaning-lock caches
    private val cache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(350, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 600
        }
    )
    private val normCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(350, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 600
        }
    )

    // Session Context Memory: recent dialogue lines + recurring game term consistency
    private val recentContext = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    private val gamingGlossary = mapOf(
        "wasted" to "قُضي عليك",
        "busted" to "تم القبض عليك",
        "mission passed" to "تمت المهمة بنجاح",
        "mission failed" to "فشلت المهمة",
        "checkpoint" to "نقطة حفظ",
        "new game" to "لعبة جديدة",
        "continue" to "متابعة",
        "resume" to "استئناف",
        "settings" to "الإعدادات",
        "controls" to "أزرار التحكم",
        "options" to "الخيارات",
        "save game" to "حفظ اللعبة",
        "load game" to "تحميل اللعبة",
        "quick save" to "حفظ سريع",
        "messages" to "الرسائل",
        "contacts" to "جهات الاتصال",
        "job list" to "قائمة المهام",
        "internet" to "الإنترنت",
        "camera" to "الكاميرا",
        "inventory" to "الحقيبة",
        "objective" to "الهدف",
        "stamina" to "التحمل",
        "armor" to "الدرع",
        "health" to "الصحة"
    )

    @Volatile private var ready = false

    suspend fun warmUp(): Boolean {
        if (ready) return true
        return runCatching {
            mlkit.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            ready = true
            true
        }.getOrDefault(false)
    }

    fun clearSessionMemory() {
        cache.clear()
        normCache.clear()
        recentContext.clear()
    }

    fun getLockedTranslation(english: String): String? {
        val clean = english.trim()
        if (clean.isEmpty()) return ""
        gamingGlossary[clean.lowercase()]?.let { return it }
        cache[clean]?.let { return it }

        val norm = normalize(clean)
        if (norm.length < 2) return null
        normCache[norm]?.let {
            cache[clean] = it
            return it
        }

        synchronized(normCache) {
            for ((k, v) in normCache) {
                if (abs(k.length - norm.length) <= 3 && similarity(k, norm) >= 0.85) {
                    cache[clean] = v
                    return v
                }
            }
        }
        return null
    }

    /**
     * Fast stage: returns locked cache, glossary, or Google Translate immediately (~80ms)
     * so overlay display is never blocked by AI latency.
     */
    suspend fun translateFast(english: String): String {
        val clean = english.trim()
        if (clean.isEmpty()) return ""
        getLockedTranslation(clean)?.let { return it }

        val google = translateGoogleOnline(clean)
        val offline = if (google.isNullOrBlank()) {
            warmUp()
            runCatching { mlkit.translate(clean).await().trim() }.getOrNull()
        } else null

        val finalAr = (google ?: offline)?.takeIf { it.isNotBlank() } ?: clean
        storeLocked(clean, finalAr)
        return finalAr
    }

    /**
     * Context-aware AI refinement stage (runs asynchronously in background when AI key is set).
     * Only upgrades the translation if AI returns valid Arabic text.
     */
    suspend fun refineWithAiIfConfigured(
        english: String,
        aiProvider: String,
        apiKey: String
    ): String? {
        if (apiKey.isBlank() || aiProvider == "google") return null
        val clean = english.trim()
        if (clean.split(" ").size < 3 || gamingGlossary.containsKey(clean.lowercase())) return null

        val contextBlock = synchronized(recentContext) {
            recentContext.takeLast(6).joinToString("\n") { "${it.first} -> ${it.second}" }
        }

        val ai = when (aiProvider) {
            "gemini" -> translateGemini(clean, apiKey, contextBlock)
            "deepseek" -> translateOpenAiCompatible(clean, apiKey, "https://api.deepseek.com/v1/chat/completions", "deepseek-chat", contextBlock)
            "openai" -> translateOpenAiCompatible(clean, apiKey, "https://api.openai.com/v1/chat/completions", "gpt-4o-mini", contextBlock)
            else -> null
        }

        val valid = ai?.takeIf { it.isNotBlank() && it.any { ch -> ch in '؀'..'ۿ' } } ?: return null
        storeLocked(clean, valid)
        return valid
    }

    private fun storeLocked(en: String, ar: String) {
        cache[en] = ar
        val norm = normalize(en)
        if (norm.isNotEmpty()) normCache[norm] = ar
        synchronized(recentContext) {
            if (recentContext.lastOrNull()?.first != en) {
                recentContext.add(en to ar)
                if (recentContext.size > 12) recentContext.removeAt(0)
            }
        }
    }

    private suspend fun translateGoogleOnline(text: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val q = URLEncoder.encode(text, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=ar&dt=t&q=$q"
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val outer = JSONArray(resp.body?.string().orEmpty())
                val sentences = outer.getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val part = sentences.getJSONArray(i).optString(0)
                    if (part.isNotEmpty()) sb.append(part)
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }

    private suspend fun translateGemini(text: String, key: String, contextBlock: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=$key"
            val prompt = buildString {
                append("You are an expert video game translator. Translate the following PlayStation game text into clear, natural Modern Standard Arabic. Keep character/place names consistent, distinguish menus from dialogue, and return ONLY the Arabic translation.\n")
                if (contextBlock.isNotBlank()) append("Recent game context:\n$contextBlock\n")
                append("Text: $text")
            }
            val payload = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply { put("parts", JSONArray().apply { put(JSONObject().put("text", prompt)) }) })
                })
                put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 140))
            }.toString()

            val req = Request.Builder().url(url).post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                json.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text").trim()
            }
        }.getOrNull()
    }

    private suspend fun translateOpenAiCompatible(text: String, key: String, url: String, model: String, contextBlock: String): String? = withContext(Dispatchers.IO) {
        val sys = "You are an expert video game translator. Translate PlayStation game dialogue, menus, and phone messages into clear, natural Arabic ONLY. Keep character/place names consistent." +
            if (contextBlock.isNotBlank()) " Recent context:\n$contextBlock" else ""
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.1)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sys))
                put(JSONObject().put("role", "user").put("content", text))
            })
        }.toString()
        val req = Request.Builder().url(url).addHeader("Authorization", "Bearer $key").post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
            }
        }.getOrNull()
    }

    private fun normalize(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return 1.0 - (prev[b.length].toDouble() / maxLen.toDouble())
    }
}
