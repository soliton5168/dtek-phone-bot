package ua.dtek.phonebot

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Один адрес: название кнопки в боте и адрес так, как он записан на сайте ДТЕК. */
data class Address(val name: String, val city: String, val street: String, val house: String) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("city", city).put("street", street).put("house", house)

    /** Конфигурация для assets/dtek.js. */
    fun dtekConfig(kind: String): JSONObject = toJson().put("kind", kind)

    companion object {
        fun fromJson(o: JSONObject) = Address(
            o.optString("name"), o.optString("city"), o.optString("street"), o.optString("house"))
    }
}

/** Настройки хранятся только в памяти приложения на телефоне (никуда не отправляются). */
object Prefs {
    const val TOKEN = "token"
    const val CHAT = "chat"
    const val ADDRESSES = "addresses"
    const val ENABLED = "enabled"
    const val STATUS = "status"
    const val LAST_OK = "last_ok" // время последнего успешного обмена с Telegram (мс)

    fun of(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences("dtek_bot", Context.MODE_PRIVATE)

    fun s(ctx: Context, key: String): String = of(ctx).getString(key, "") ?: ""

    fun addresses(ctx: Context): List<Address> {
        val arr = try { JSONArray(s(ctx, ADDRESSES).ifEmpty { "[]" }) } catch (_: Exception) { JSONArray() }
        return (0 until arr.length()).map { Address.fromJson(arr.getJSONObject(it)) }
            .filter { it.name.isNotBlank() && it.city.isNotBlank() }
    }

    fun saveAddresses(ctx: Context, list: List<Address>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        of(ctx).edit().putString(ADDRESSES, arr.toString()).apply()
    }

    fun setStatus(ctx: Context, text: String) {
        val time = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date())
        of(ctx).edit().putString(STATUS, "$time — $text").apply()
    }
}
