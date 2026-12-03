package ua.dtek.phonebot

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID

/**
 * Открывает страницу ДТЕК в невидимом встроенном браузере (WebView) — это настоящий Chromium,
 * поэтому защита сайта от ботов его пропускает, — выполняет assets/dtek.js и возвращает готовый текст.
 *
 * Безопасность: никакого «моста» из страницы в приложение нет. Скрипт кладёт результат
 * в переменную со случайным именем, а приложение само читает её из главного окна страницы
 * (evaluateJavascript), и только пока открыт сайт ДТЕК. Встроенные чужие фреймы до приложения не достают.
 * Вызывать только из главного потока.
 */
class DtekFetcher(private val ctx: Context) {

    companion object {
        const val URL = "https://www.dtek-dnem.com.ua/ua/shutdowns"
        private const val SITE = "https://www.dtek-dnem.com.ua/"
        const val TIMEOUT_MS = 120_000L
        private const val POLL_MS = 1_000L
    }

    private val main = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    fun fetch(config: JSONObject, done: (ok: Boolean, text: String) -> Unit) {
        val script = ctx.assets.open("dtek.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
        // Имя переменной для результата знает только приложение.
        val key = "__dtek_" + UUID.randomUUID().toString().replace("-", "")
        config.put("key", key)
        val web = WebView(ctx.applicationContext)
        var finished = false
        lateinit var poll: Runnable
        lateinit var timeout: Runnable

        fun finish(ok: Boolean, text: String) {
            if (finished) return
            finished = true
            main.removeCallbacks(poll)
            main.removeCallbacks(timeout)
            main.post {
                try { web.stopLoading(); web.destroy() } catch (_: Throwable) {}
            }
            done(ok, text)
        }

        fun onValue(raw: String?) {
            if (finished || raw == null) return
            // evaluateJavascript возвращает значение в виде JSON: строку в кавычках или null.
            val s = try { JSONTokener(raw).nextValue() as? String } catch (_: Exception) { null }
            if (s.isNullOrEmpty()) return
            try {
                val r = JSONObject(s)
                if (r.optBoolean("ok")) finish(true, r.optString("text"))
                else finish(false, r.optString("error", "неизвестная ошибка"))
            } catch (e: Exception) {
                finish(false, "ошибка разбора ответа: ${e.message}")
            }
        }

        poll = Runnable {
            if (finished) return@Runnable
            if ((web.url ?: "").startsWith(SITE)) {
                web.evaluateJavascript("window['$key'] || ''") { onValue(it) }
            }
            main.postDelayed(poll, POLL_MS)
        }
        timeout = Runnable { finish(false, "сайт ДТЕК не ответил за 2 минуты") }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false     // никаких файлов телефона
            allowContentAccess = false
            setGeolocationEnabled(false)
            userAgentString = userAgentString.replace("; wv", "")
        }
        // Невидимому WebView всё равно нужен размер, иначе часть скриптов сайта не работает.
        web.measure(1080, 1920)
        web.layout(0, 0, 1080, 1920)

        web.webViewClient = object : WebViewClient() {
            // Переходы только по https: никаких intent:, tel:, file: и т. п.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme != "https"

            override fun onPageFinished(view: WebView, url: String) {
                // Защита сайта может перезагрузить страницу — скрипт внедряется в каждую загрузку,
                // а первый результат выигрывает.
                if (finished || !url.startsWith(SITE)) return
                view.evaluateJavascript(script, null)
                view.evaluateJavascript("window.__dtekRun($config);", null)
            }
        }

        main.postDelayed(timeout, TIMEOUT_MS)
        main.postDelayed(poll, POLL_MS)
        web.loadUrl(URL)
    }
}
