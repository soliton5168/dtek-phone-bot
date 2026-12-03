package ua.dtek.phonebot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Постоянно работающий сервис: ждёт сообщений боту в Telegram и на каждое отвечает
 * свежими данными с сайта ДТЕК по выбранному адресу.
 */
class BotService : Service() {

    companion object {
        private const val CHANNEL = "bot"
        private const val NOTIF_ID = 1
        private const val MAX_AGE_SEC = 300 // старые сообщения (телефон был выключен) не обрабатываем

        fun start(ctx: Context) {
            Prefs.of(ctx).edit().putBoolean(Prefs.ENABLED, true).apply()
            val i = Intent(ctx, BotService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            Prefs.of(ctx).edit().putBoolean(Prefs.ENABLED, false).apply()
            ctx.stopService(Intent(ctx, BotService::class.java))
        }
    }

    @Volatile private var running = false
    private var worker: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Работа бота", NotificationManager.IMPORTANCE_LOW))
        val notif = notification("Ждёт команды в Telegram")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle("ДТЕК бот работает")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker?.isAlive != true) {
            running = true
            worker = Thread({ loop() }, "telegram-poll").also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        super.onDestroy()
    }

    private fun loop() {
        val token = Prefs.s(this, Prefs.TOKEN)
        val chat = Prefs.s(this, Prefs.CHAT)
        if (token.isEmpty() || chat.isEmpty()) {
            Prefs.setStatus(this, "не заданы токен бота или chat_id")
            stopSelf()
            return
        }
        val tg = Telegram(token)
        var offset: Long? = null
        Prefs.setStatus(this, "бот запущен, ждёт команды")
        while (running) {
            try {
                val ups = tg.updates(offset, 50)
                for (i in 0 until ups.length()) {
                    val u = ups.getJSONObject(i)
                    offset = u.getLong("update_id") + 1
                    val m = u.optJSONObject("message") ?: continue
                    val from = m.optJSONObject("chat")?.optLong("id")?.toString()
                    if (from != chat) continue // чужие чаты игнорируем
                    val age = System.currentTimeMillis() / 1000 - m.optLong("date")
                    if (age > MAX_AGE_SEC) continue
                    handle(tg, chat, m.optString("text"))
                }
            } catch (e: TelegramException) {
                // 409: в этот момент сообщения бота читает другая программа — пробуем снова.
                if (e.code != 409) Prefs.setStatus(this, "ошибка Telegram ${e.code}")
                sleep(if (e.code == 409) 2_000 else 15_000)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                Prefs.setStatus(this, "нет связи: ${e.javaClass.simpleName}")
                sleep(15_000)
            }
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { running = false }
    }

    /** Разбор команды: «💡 Дом», «🗓 Дом», «📋 Все адреса» или просто название адреса. */
    private fun handle(tg: Telegram, chat: String, raw: String) {
        val addrs = Prefs.addresses(this)
        tg.buttons = addrs.map { it.name }
        if (addrs.isEmpty()) {
            tg.send(chat, "⚙️ В приложении на телефоне ещё не добавлен ни один адрес.")
            return
        }
        val text = raw.trim()
        val week = text.startsWith(Telegram.WEEK)
        val name = text.removePrefix(Telegram.WEEK).removePrefix(Telegram.STATUS).trim()
        val targets: List<Address> = when {
            text == Telegram.ALL || name.equals("все", true) || name.equals("все адреса", true) -> addrs
            else -> addrs.filter { it.name.equals(name, ignoreCase = true) }
        }
        val chosen = when {
            targets.isNotEmpty() -> targets
            addrs.size == 1 -> addrs // один адрес — любое сообщение означает «статус»
            else -> {
                tg.send(chat, "Выберите адрес кнопкой ниже:\n" +
                    addrs.joinToString("\n") { "• ${esc(it.name)}" })
                return
            }
        }

        val wl = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dtek:answer")
        wl.acquire(10 * 60_000L)
        try {
            tg.send(chat, "⏳ Проверяю сайт ДТЕК…")
            for (a in chosen) {
                val (ok, result) = fetch(a, if (week) "week" else "status")
                if (ok) tg.send(chat, result)
                else tg.send(chat, "⚠️ ${esc(a.name)}: не удалось получить данные с сайта ДТЕК — " +
                    esc(result.ifEmpty { "нет ответа" }))
            }
            Prefs.setStatus(this, "ответил на «${raw.take(30)}»")
            updateNotification("Последний ответ: " + Prefs.s(this, Prefs.STATUS).substringBefore(" — "))
        } finally {
            if (wl.isHeld) wl.release()
        }
    }

    /** Открывает сайт для одного адреса; ждёт результат (WebView работает в главном потоке). */
    private fun fetch(a: Address, kind: String): Pair<Boolean, String> {
        val latch = CountDownLatch(1)
        var ok = false
        var result = ""
        main.post {
            DtekFetcher(this).fetch(a.dtekConfig(kind)) { o, t -> ok = o; result = t; latch.countDown() }
        }
        latch.await(150, TimeUnit.SECONDS)
        return ok to result
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
