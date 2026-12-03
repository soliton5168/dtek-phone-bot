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
        private const val STALE_MS = 4 * 60_000L // рабочий поток молчит дольше — считаем зависшим

        /** Запущенный сервис (в этом процессе) или null, если система его остановила. */
        @Volatile var instance: BotService? = null
            private set

        /** Последний признак жизни рабочего потока. */
        @Volatile private var beat = 0L

        /** Включить бота и запустить сервис (по кнопке в приложении). */
        fun start(ctx: Context) {
            Prefs.of(ctx).edit().putBoolean(Prefs.ENABLED, true).apply()
            Watchdog.schedule(ctx)
            ensure(ctx)
        }

        /** Убедиться, что сервис запущен и рабочий поток жив; если нет — запустить заново. */
        fun ensure(ctx: Context) {
            Watchdog.schedule(ctx)
            val s = instance
            if (s != null) { s.ensureWorker(); return }
            try {
                ctx.startForegroundService(Intent(ctx, BotService::class.java))
            } catch (e: Exception) {
                // Android не всегда разрешает запуск из фона — тогда поможет открыть приложение.
                Prefs.setStatus(ctx, "система не дала запуститься в фоне (${e.javaClass.simpleName})")
            }
        }

        fun stop(ctx: Context) {
            Prefs.of(ctx).edit().putBoolean(Prefs.ENABLED, false).apply()
            Watchdog.cancel(ctx)
            ctx.stopService(Intent(ctx, BotService::class.java))
        }
    }

    @Volatile private var running = false
    @Volatile private var generation = 0
    private var worker: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Работа бота", NotificationManager.IMPORTANCE_LOW))
        val notif = notification("Ждёт команды в Telegram")
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            Prefs.setStatus(this, "система не дала запуститься в фоне (${e.javaClass.simpleName})")
            stopSelf()
            return
        }
        instance = this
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
        if (instance !== this) return START_NOT_STICKY // не удалось стать фоновым сервисом
        ensureWorker()
        return START_STICKY
    }

    /** Запускает рабочий поток, если его нет, он завершился или завис. */
    @Synchronized
    fun ensureWorker() {
        val w = worker
        if (w != null && w.isAlive && System.currentTimeMillis() - beat < STALE_MS) return
        w?.interrupt()
        running = true
        beat = System.currentTimeMillis()
        val gen = ++generation
        worker = Thread({ loop(gen) }, "telegram-poll").also { it.start() }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        running = false
        generation++
        worker?.interrupt()
        super.onDestroy()
    }

    private fun alive(gen: Int) = running && gen == generation

    private fun loop(gen: Int) {
        var offset: Long? = null
        var first = true
        Prefs.setStatus(this, "бот запущен, ждёт команды")
        while (alive(gen)) {
            beat = System.currentTimeMillis()
            // Настройки читаем каждый раз: после «Сохранить» перезапуск не нужен.
            val token = Prefs.s(this, Prefs.TOKEN)
            val chat = Prefs.s(this, Prefs.CHAT)
            if (token.isEmpty() || chat.isEmpty()) {
                Prefs.setStatus(this, "не заданы токен бота или chat_id")
                sleep(15_000)
                continue
            }
            try {
                val tg = Telegram(token)
                // Первый запрос короткий — чтобы сразу появилась связь и забрались ждущие команды.
                val ups = tg.updates(offset, if (first) 0 else 50)
                first = false
                if (!alive(gen)) break
                Prefs.of(this).edit().putLong(Prefs.LAST_OK, System.currentTimeMillis()).apply()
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
                if (e.code == 401) Prefs.setStatus(this, "Telegram не принял токен бота (401)")
                else if (e.code != 409) Prefs.setStatus(this, "ошибка Telegram ${e.code}")
                sleep(if (e.code == 409) 2_000 else 15_000)
            } catch (e: InterruptedException) {
                break
            } catch (e: Throwable) {
                // Любая ошибка — не повод останавливаться: ждём и пробуем снова.
                Prefs.setStatus(this, "нет связи: ${e.javaClass.simpleName}")
                sleep(15_000)
            }
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    /** Разбор команды: «💡 Дом», «📋 Все адреса» или просто название адреса. */
    private fun handle(tg: Telegram, chat: String, raw: String) {
        val addrs = Prefs.addresses(this)
        tg.buttons = addrs.map { it.name }
        if (addrs.isEmpty()) {
            tg.send(chat, "⚙️ В приложении на телефоне ещё не добавлен ни один адрес.")
            return
        }
        val text = raw.trim()
        val name = text.removePrefix(Telegram.OLD_WEEK).removePrefix(Telegram.STATUS).trim()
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
                beat = System.currentTimeMillis()
                val (ok, result) = fetch(a, "status")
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
