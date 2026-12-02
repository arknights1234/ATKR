package io.github.arknights1234.atkr

import android.content.Context
import java.io.IOException
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** (glossary name, entries in priority order). */
typealias GlossarySpec = Pair<String, List<Pair<String, String>>>

/**
 * Keeps the DeepL account glossary in step with the runtime dictionary, like glossary_sync.py.
 *
 * The dictionary carries the glossary (table deepl_glossary, name in metadata). An account that
 * already holds an app glossary gets the new one when the dictionary's glossary name changes.
 */
object GlossaryUploader {
    const val NAME_PREFIX = "arknights_glossary"
    const val ASSET = "glossary_arknights_glossary_v3.csv"
    private const val LOOKUP_TIMEOUT_MS = 8000
    private const val UPLOAD_TIMEOUT_MS = 60000

    /** The upload itself failed, as opposed to reading the account. */
    class UploadFailed(cause: Throwable) : IOException(cause.message, cause)

    /** Method, path, body, timeout -> response text, in place of the real DeepL API. For tests. */
    internal var fakeApi: ((String, String, JSONObject?, Int) -> String)? = null

    /** The button: puts the dictionary's glossary on the account, or the bundled file for an older dictionary. */
    fun upload(context: Context, apiKey: String): String {
        val wanted = Dictionary.open(context).use { it.glossary() } ?: bundled(context)
        return sync(apiKey, wanted, createWhenAbsent = true).second
    }

    private fun bundled(context: Context): GlossarySpec {
        val entries = context.assets.open(ASSET).reader(Charsets.UTF_8).use { readGlossary(it) }
        if (entries.isEmpty()) throw IOException("용어집 파일이 비어 있습니다")
        return ASSET.removePrefix("glossary_").removeSuffix(".csv") to entries
    }

    /**
     * ((glossary id, name) to translate with, or null, message).
     *
     * Without an app glossary on the account nothing is uploaded unless createWhenAbsent. With
     * wanted == null (an older dictionary) the account's newest app glossary is used as before.
     * A new glossary replaces the old ones only after it exists. Throws IOException when the
     * account cannot be read and UploadFailed when the upload fails.
     */
    fun sync(apiKey: String, wanted: GlossarySpec?, createWhenAbsent: Boolean): Pair<Pair<String, String>?, String> {
        val call = fakeApi ?: { method: String, path: String, body: JSONObject?, timeout: Int -> request(apiKey, method, path, body, timeout) }
        val existing = JSONObject(call("GET", "/v2/glossaries", null, LOOKUP_TIMEOUT_MS)).getJSONArray("glossaries")
            .let { list -> (0 until list.length()).map { list.getJSONObject(it) } }
            .filter {
                it.optString("name").startsWith(NAME_PREFIX) &&
                    it.optString("source_lang").equals("ZH", true) && it.optString("target_lang").equals("KO", true)
            }
        val ready = existing.filter { it.optBoolean("ready") }
        if (wanted == null) {
            val newest = ready.maxByOrNull { it.optString("creation_time") } ?: return null to "계정에 앱 용어집이 없습니다"
            return (newest.getString("glossary_id") to newest.optString("name")) to "계정 용어집 사용: ${newest.optString("name")}"
        }
        val (name, entries) = wanted
        ready.filter { it.optString("name") == name }.maxByOrNull { it.optString("creation_time") }?.let {
            return (it.getString("glossary_id") to name) to "이미 등록되어 있습니다: $name (용어 ${"%,d".format(entries.size)}개)"
        }
        if (existing.isEmpty() && !createWhenAbsent) return null to "계정에 앱 용어집이 없습니다"
        val body = JSONObject()
            .put("name", name)
            .put("source_lang", "zh")
            .put("target_lang", "ko")
            .put("entries", entries.joinToString("\n") { "${it.first}\t${it.second}" })
            .put("entries_format", "tsv")
        val created = try {
            JSONObject(call("POST", "/v2/glossaries", body, UPLOAD_TIMEOUT_MS))
        } catch (error: IOException) {
            throw UploadFailed(error)
        }
        // Only after the new glossary exists, so a failed upload leaves the old one in use.
        val failed = existing.count { runCatching { call("DELETE", "/v2/glossaries/${it.getString("glossary_id")}", null, LOOKUP_TIMEOUT_MS) }.isFailure }
        val count = created.optInt("entry_count", entries.size)
        val message = "용어집 등록 완료: $name (용어 ${"%,d".format(count)}개)" +
            if (failed > 0) ". 이전 용어집 ${failed}개는 지우지 못했지만, 새 용어집이 사용됩니다." else ""
        return (created.getString("glossary_id") to name) to message
    }

    /** (source, target) pairs from DeepL's CSV format: source, target, source language, target language. */
    fun readGlossary(reader: Reader): List<Pair<String, String>> {
        val entries = LinkedHashMap<String, String>()
        for (row in parseCsv(reader.readText().removePrefix("﻿"))) {
            if (row.size < 2) continue
            // TSV upload cannot carry tabs or line breaks inside a term.
            val source = collapseSpaces(row[0])
            val target = collapseSpaces(row[1])
            if (source.isNotEmpty() && target.isNotEmpty()) entries.putIfAbsent(source, target)
        }
        return entries.toList()
    }

    /** Python's " ".join(text.split()), which also treats no-break and ideographic spaces as spaces. */
    private val SPACES = Regex("[\\s\\u001C-\\u001F\\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")

    private fun collapseSpaces(text: String) = text.split(SPACES).filter { it.isNotEmpty() }.joinToString(" ")

    /** RFC 4180 CSV: quoted fields may hold commas, line breaks and doubled quotes. */
    fun parseCsv(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                quoted && char == '"' && index + 1 < text.length && text[index + 1] == '"' -> { field.append('"'); index++ }
                char == '"' -> quoted = !quoted
                !quoted && char == ',' -> { row.add(field.toString()); field.clear() }
                !quoted && (char == '\n' || char == '\r') -> {
                    if (char == '\r' && index + 1 < text.length && text[index + 1] == '\n') index++
                    row.add(field.toString()); field.clear()
                    if (row.any { it.isNotEmpty() }) rows.add(row)
                    row = ArrayList()
                }
                else -> field.append(char)
            }
            index++
        }
        row.add(field.toString())
        if (row.any { it.isNotEmpty() }) rows.add(row)
        return rows
    }

    private fun request(apiKey: String, method: String, path: String, body: JSONObject?, timeoutMs: Int): String {
        val host = if (apiKey.endsWith(":fx")) "api-free.deepl.com" else "api.deepl.com"
        val connection = URL("https://$host$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.requestMethod = method
            connection.setRequestProperty("Authorization", "DeepL-Auth-Key $apiKey")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                throw IOException("DeepL API 오류 (HTTP $code) $detail".trim())
            }
            return connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            connection.disconnect()
        }
    }
}
