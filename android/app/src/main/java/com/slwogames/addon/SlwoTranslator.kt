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
        .readTimeout(2000, TimeUnit.MILLISECONDS)
        .build()

    // Exact LRU cache + normalized fuzzy meaning-lock cache
    private val cache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(300, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 500
        }
    )
    private val normCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(300, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 500
        }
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

    /**
     * Checks if this English phrase (or a 86%+ similar OCR variant) already has a locked Arabic translation.
     * Prevents translation meaning from flipping every fraction of a second due to minor OCR noise.
     */
    fun getLockedTranslation(english: String): String? {
        val clean = english.trim()
        if (clean.isEmpty()) return ""
        cache[clean]?.let { return it }

        val norm = normalize(clean)
        if (norm.length < 2) return null
        normCache[norm]?.let {
            cache[clean] = it
            return it
        }

        synchronized(normCache) {
            for ((k, v) in normCache) {
                if (kotlin.math.abs(k.length - norm.length) <= 3 && similarity(k, norm) >= 0.86) {
                    cache[clean] = v
                    return v
                }
            }
        }
        return null
    }

    suspend fun translate(
        english: String,
        aiProvider: String = "google",
        apiKey: String = ""
    ): String {
        val clean = english.trim()
        if (clean.isEmpty()) return ""

        getLockedTranslation(clean)?.let { return it }

        var result: String? = null
        if (apiKey.isNotBlank()) {
            result = when (aiProvider) {
                "gemini" -> translateGemini(clean, apiKey)
                "deepseek" -> translateOpenAiCompatible(clean, apiKey, "https://api.deepseek.com/v1/chat/completions", "deepseek-chat")
                "openai" -> translateOpenAiCompatible(clean, apiKey, "https://api.openai.com/v1/chat/completions", "gpt-4o-mini")
                else -> null
            }
        }

        if (result.isNullOrBlank()) {
            result = translateGoogleOnline(clean)
        }

        if (result.isNullOrBlank()) {
            warmUp()
            result = runCatching { mlkit.translate(clean).await().trim() }.getOrNull()
        }

        val finalAr = result?.takeIf { it.isNotBlank() } ?: clean
        cache[clean] = finalAr
        val norm = normalize(clean)
        if (norm.isNotEmpty()) normCache[norm] = finalAr
        return finalAr
    }

    private suspend fun translateGoogleOnline(text: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val q = URLEncoder.encode(text, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=ar&dt=t&q=$q"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val outer = JSONArray(body)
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

    private suspend fun translateGemini(text: String, key: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=$key"
            val prompt = "Translate this PlayStation game text (dialogue, menu, GTA phone, or HUD) into natural, accurate Arabic. Return ONLY the Arabic translation with no explanation:\n$text"
            val payload = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().put("text", prompt))
                        })
                    })
                })
                put("generationConfig", JSONObject().put("temperature", 0.1).put("maxOutputTokens", 120))
            }.toString()

            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                json.getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getString("text")
                    .trim()
            }
        }.getOrNull()
    }

    private suspend fun translateOpenAiCompatible(text: String, key: String, url: String, model: String): String? = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.1)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", "Translate this PlayStation game text (dialogue, menu, phone message, or HUD) to natural Arabic ONLY."))
                put(JSONObject().put("role", "user").put("content", text))
            })
        }.toString()

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $key")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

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
