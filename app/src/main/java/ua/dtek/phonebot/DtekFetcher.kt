package ua.dtek.phonebot

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Открывает страницу ДТЕК в невидимом встроенном браузере (WebView) — это настоящий Chromium,
 * поэтому защита сайта от ботов его пропускает, — выполняет assets/dtek.js и возвращает готовый текст.
 * Вызывать только из главного потока.
 */
class DtekFetcher(private val ctx: Context) {

    companion object {
        const val URL = "https://www.dtek-dnem.com.ua/ua/shutdowns"
        const val TIMEOUT_MS = 120_000L
    }

    private val main = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    fun fetch(config: JSONObject, done: (ok: Boolean, text: String) -> Unit) {
        val script = ctx.assets.open("dtek.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val web = WebView(ctx.applicationContext)
        var finished = false

        fun finish(ok: Boolean, text: String) {
            if (finished) return
            finished = true
            main.post {
                try { web.stopLoading(); web.destroy() } catch (_: Throwable) {}
            }
            done(ok, text)
        }

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = web.settings.userAgentString.replace("; wv", "")
        // Невидимому WebView всё равно нужен размер, иначе часть скриптов сайта не работает.
        web.measure(1080, 1920)
        web.layout(0, 0, 1080, 1920)

        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun onResult(json: String) {
                main.post {
                    try {
                        val r = JSONObject(json)
                        if (r.optBoolean("ok")) finish(true, r.optString("text"))
                        else finish(false, r.optString("error", "неизвестная ошибка"))
                    } catch (e: Exception) {
                        finish(false, "ошибка разбора ответа: ${e.message}")
                    }
                }
            }
        }, "DtekBridge")

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                // Защита сайта может перезагрузить страницу — скрипт внедряется в каждую загрузку,
                // а первый результат выигрывает.
                if (finished || !url.startsWith("https://www.dtek-dnem.com.ua/")) return
                view.evaluateJavascript(script, null)
                view.evaluateJavascript("window.__dtekRun($config);", null)
            }
        }

        main.postDelayed({ finish(false, "сайт ДТЕК не ответил за 2 минуты") }, TIMEOUT_MS)
        web.loadUrl(URL)
    }
}
