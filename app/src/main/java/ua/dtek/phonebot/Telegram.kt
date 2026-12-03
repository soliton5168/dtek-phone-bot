package ua.dtek.phonebot

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class TelegramException(val code: Int, message: String) : IOException(message)

/** Минимальный клиент Telegram Bot API (только HTTPS-запросы к api.telegram.org). */
class Telegram(private val token: String) {

    companion object {
        const val STATUS = "💡"
        const val OLD_WEEK = "🗓" // кнопки прежней версии — понимаем их как обычный статус
        const val ALL = "📋 Все адреса"

        /** Кнопки под чатом: «💡 Название» на каждый адрес (по две в ряд), плюс «Все адреса». */
        fun keyboard(names: List<String>): JSONObject {
            val rows = JSONArray()
            names.chunked(2).forEach { pair ->
                val row = JSONArray()
                pair.forEach { n -> row.put(JSONObject().put("text", "$STATUS $n")) }
                rows.put(row)
            }
            if (names.size > 1) rows.put(JSONArray().put(JSONObject().put("text", ALL)))
            return JSONObject().put("keyboard", rows)
                .put("resize_keyboard", true).put("is_persistent", true)
        }

        /**
         * Делит длинный текст на сообщения до [limit] символов (у Telegram предел 4096).
         * Режет между абзацами, затем между строками — чтобы не разорвать HTML-теги.
         */
        fun split(text: String, limit: Int = 4000): List<String> {
            val blocks = text.split("\n\n").flatMap { b ->
                if (b.length <= limit) listOf(b)
                else pack(b.split("\n").flatMap { it.chunked(limit) }, "\n", limit)
            }
            return pack(blocks, "\n\n", limit).filter { it.isNotBlank() }
        }

        private fun pack(items: List<String>, sep: String, limit: Int): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            for (item in items) {
                if (cur.isNotEmpty() && cur.length + sep.length + item.length > limit) {
                    out.add(cur.toString()); cur.setLength(0)
                }
                if (cur.isNotEmpty()) cur.append(sep)
                cur.append(item)
            }
            if (cur.isNotEmpty()) out.add(cur.toString())
            return out
        }
    }

    /** Названия адресов для кнопок; задаются перед отправкой сообщений. */
    var buttons: List<String> = emptyList()

    fun call(method: String, params: JSONObject, readTimeoutMs: Int = 30_000): JSONObject {
        val conn = URL("https://api.telegram.org/bot$token/$method").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20_000
            conn.readTimeout = readTimeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(params.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw TelegramException(code, "Telegram $code: ${body.take(200)}")
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    fun send(chatId: String, text: String) {
        for (part in split(text)) {
            call("sendMessage", JSONObject()
                .put("chat_id", chatId)
                .put("text", part)
                .put("parse_mode", "HTML")
                .put("disable_web_page_preview", true)
                .put("reply_markup", keyboard(buttons)))
        }
    }

    /** Долгий опрос: ждёт новые сообщения до [timeoutSec] секунд. */
    fun updates(offset: Long?, timeoutSec: Int): JSONArray {
        val p = JSONObject().put("timeout", timeoutSec)
            .put("allowed_updates", JSONArray().put("message"))
        if (offset != null) p.put("offset", offset)
        return call("getUpdates", p, (timeoutSec + 20) * 1000).optJSONArray("result") ?: JSONArray()
    }
}
