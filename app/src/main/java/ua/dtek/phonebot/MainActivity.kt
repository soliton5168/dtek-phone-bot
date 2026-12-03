package ua.dtek.phonebot

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Html
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/** Экран настроек: токен бота, chat_id, список адресов; запуск/остановка бота; проверка сайта. */
class MainActivity : Activity() {

    private class AddressRow(
        val box: LinearLayout,
        val name: EditText, val city: EditText, val street: EditText, val house: EditText,
    ) {
        fun value() = Address(name.text.toString().trim(), city.text.toString().trim(),
            street.text.toString().trim(), house.text.toString().trim())
    }

    private var pad = 0
    private lateinit var status: TextView
    private lateinit var result: TextView
    private lateinit var token: EditText
    private lateinit var chat: EditText
    private lateinit var addrBox: LinearLayout
    private val rows = mutableListOf<AddressRow>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        root.addView(label("ДТЕК бот", 22f))
        status = label("").also { root.addView(it) }

        root.addView(label("Токен бота (из @BotFather → /mybots → API Token)"))
        token = edit(Prefs.s(this, Prefs.TOKEN), "123456:ABC…", secret = true).also { root.addView(it) }
        root.addView(label("chat_id (кнопка ниже заполнит сама)"))
        chat = edit(Prefs.s(this, Prefs.CHAT), "chat_id").also { root.addView(it) }
        root.addView(button("Определить chat_id (сначала напишите боту /start)") { detectChat() })

        root.addView(label("Адреса", 18f).also { it.setPadding(0, pad, 0, 0) })
        root.addView(label("Название — это текст кнопки в боте. Адрес пишите так, как он записан на сайте ДТЕК."))
        addrBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(addrBox)
        Prefs.addresses(this).forEach { addRow(it) }
        if (rows.isEmpty()) addRow(Address("", "", "", ""))
        root.addView(button("➕ Добавить адрес") { addRow(Address("", "", "", "")) })

        root.addView(label("").also { it.setPadding(0, pad / 2, 0, 0) })
        root.addView(button("💾 Сохранить и запустить бота") { saveAndStart() })
        root.addView(button("⏹ Остановить бота") {
            BotService.stop(this)
            Prefs.of(this).edit().remove(Prefs.LAST_OK).apply()
            Prefs.setStatus(this, "бот остановлен"); refresh()
        })
        root.addView(button("🔋 Разрешить работу в фоне (отключить экономию батареи)") { askBattery() })

        result = TextView(this).apply { setPadding(0, pad, 0, pad); setTextIsSelectable(true) }
        root.addView(result)

        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    private val ui = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 2_000) }
    }

    override fun onResume() {
        super.onResume()
        // Открыли приложение — заодно поднимаем бота, если система его остановила.
        if (Prefs.of(this).getBoolean(Prefs.ENABLED, false)) BotService.ensure(this)
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        super.onPause()
    }

    // ---------- элементы экрана ----------

    private fun label(text: String, size: Float = 14f) = TextView(this).apply {
        this.text = text; textSize = size; setPadding(0, pad / 2, 0, 0)
    }

    private fun edit(value: String, hint: String, secret: Boolean = false) = EditText(this).apply {
        setText(value); this.hint = hint; isSingleLine = true
        // Токен показывается точками: его не видно на экране и в списке недавних приложений.
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; setOnClickListener { onClick() }
    }

    private fun addRow(a: Address) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
            setBackgroundColor(Color.argb(20, 128, 128, 128))
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 }
        val row = AddressRow(box,
            edit(a.name, "Название кнопки (например: Дом)"),
            edit(a.city, "Населённый пункт (например: м. Дніпро)"),
            edit(a.street, "Улица (например: вул. Шевченка)"),
            edit(a.house, "Дом (например: 12)"))
        listOf(row.name, row.city, row.street, row.house).forEach { box.addView(it) }
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(button("🔍 Проверить") { checkNow(row.value()) })
        actions.addView(button("🗑 Удалить") {
            addrBox.removeView(box); rows.remove(row)
        })
        box.addView(actions)
        rows.add(row)
        addrBox.addView(box, lp)
    }

    // ---------- действия ----------

    private fun save(): Boolean {
        val list = rows.map { it.value() }.filter { it.name.isNotEmpty() || it.city.isNotEmpty() }
        val names = list.map { it.name.lowercase() }
        when {
            list.any { it.name.isEmpty() || it.city.isEmpty() || it.street.isEmpty() || it.house.isEmpty() } -> {
                toast("Заполните у каждого адреса название, населённый пункт, улицу и дом"); return false
            }
            names.size != names.toSet().size -> { toast("Названия адресов не должны повторяться"); return false }
        }
        Prefs.of(this).edit()
            .putString(Prefs.TOKEN, token.text.toString().trim())
            .putString(Prefs.CHAT, chat.text.toString().trim())
            .apply()
        Prefs.saveAddresses(this, list)
        return true
    }

    private fun saveAndStart() {
        if (!save()) return
        if (Prefs.s(this, Prefs.TOKEN).isEmpty() || Prefs.s(this, Prefs.CHAT).isEmpty()) {
            toast("Нужны токен бота и chat_id"); return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        // Сервис сам перечитывает настройки; если он остановлен или завис — запустится заново.
        BotService.start(this)
        // Сообщение в бот с обновлёнными кнопками адресов.
        val names = Prefs.addresses(this).map { it.name }
        Thread {
            try {
                Telegram(Prefs.s(this, Prefs.TOKEN)).apply { buttons = names }
                    .send(Prefs.s(this, Prefs.CHAT), "⚙️ Бот на телефоне запущен. Адреса: " +
                        names.joinToString(", ").replace("<", "&lt;"))
                runOnUiThread { toast("Сохранено. Кнопки адресов отправлены в бот") }
            } catch (e: Exception) {
                runOnUiThread { toast("Сохранено, но сообщение в бот не отправилось: ${e.message}") }
            }
        }.start()
        refresh()
    }

    /** Состояние бота на самом деле: запущен ли сервис и когда последний раз была связь с Telegram. */
    private fun refresh() {
        val p = Prefs.of(this)
        val on = p.getBoolean(Prefs.ENABLED, false)
        val lastOk = p.getLong(Prefs.LAST_OK, 0L)
        val ago = System.currentTimeMillis() - lastOk
        val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(lastOk))
        val head = when {
            !on -> "⚪ Бот выключен"
            BotService.instance == null -> "🔴 Бот не запущен — нажмите «Сохранить и запустить бота»"
            ago < 2 * 60_000L -> "🟢 Бот работает, связь с Telegram есть"
            lastOk == 0L -> "🟡 Бот подключается к Telegram…"
            else -> "🟠 Нет связи с Telegram с $time — проверьте интернет"
        }
        val pm = getSystemService(PowerManager::class.java)
        val battery = if (pm.isIgnoringBatteryOptimizations(packageName)) ""
                      else "\n⚠️ Работа в фоне не разрешена — нажмите кнопку «🔋 Разрешить работу в фоне»"
        val st = Prefs.s(this, Prefs.STATUS)
        status.text = head + battery + (if (st.isNotEmpty()) "\n$st" else "")
    }

    private fun detectChat() {
        val t = token.text.toString().trim()
        if (t.isEmpty()) { toast("Сначала впишите токен бота"); return }
        Thread {
            val msg = try {
                val ups = Telegram(t).call("getUpdates", JSONObject().put("timeout", 0)).optJSONArray("result")
                var id = ""
                if (ups != null) for (i in 0 until ups.length()) {
                    ups.getJSONObject(i).optJSONObject("message")?.optJSONObject("chat")?.let {
                        id = it.optLong("id").toString()
                    }
                }
                if (id.isEmpty()) "Сообщений нет: напишите боту /start и нажмите снова"
                else { runOnUiThread { chat.setText(id) }; "chat_id найден: $id" }
            } catch (e: TelegramException) {
                if (e.code == 409) "Бот уже где-то запущен — остановите его и нажмите снова" else "Ошибка: ${e.message}"
            } catch (e: Exception) {
                "Ошибка: ${e.message}"
            }
            runOnUiThread { toast(msg) }
        }.start()
    }

    @SuppressLint("SetTextI18n")
    private fun checkNow(a: Address) {
        if (a.city.isEmpty() || a.street.isEmpty() || a.house.isEmpty()) {
            toast("Заполните населённый пункт, улицу и дом"); return
        }
        result.text = "⏳ Проверяю сайт ДТЕК…"
        DtekFetcher(this).fetch(a.dtekConfig("status")) { ok, text ->
            runOnUiThread {
                result.text = if (ok) Html.fromHtml(text.replace("\n", "<br>"), Html.FROM_HTML_MODE_LEGACY)
                              else "⚠️ $text"
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) { toast("Уже разрешено"); return }
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
