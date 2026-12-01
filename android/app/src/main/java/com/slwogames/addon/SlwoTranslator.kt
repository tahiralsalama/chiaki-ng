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
import java.util.Collections
import java.util.concurrent.TimeUnit

class SlwoTranslator {
    private val mlkit = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
    )
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val cache = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(200, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 400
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

    suspend fun translate(english: String, apiKey: String = "", apiUrl: String = "https://api.deepseek.com/v1/chat/completions"): String {
        val clean = english.trim()
        if (clean.isEmpty()) return ""
        cache[clean]?.let { return it }

        if (apiKey.isNotBlank()) {
            val ai = translateCloud(clean, apiKey, apiUrl)
            if (!ai.isNullOrBlank()) {
                cache[clean] = ai
                return ai
            }
        }

        warmUp()
        val offline = runCatching { mlkit.translate(clean).await().trim() }.getOrElse { clean }
        cache[clean] = offline
        return offline
    }

    private suspend fun translateCloud(text: String, key: String, url: String): String? = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("model", "deepseek-chat")
            put("temperature", 0.2)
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
}
