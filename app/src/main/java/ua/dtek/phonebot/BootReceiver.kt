package ua.dtek.phonebot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** После перезагрузки телефона или обновления приложения бот запускается сам, если был включён. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (Prefs.of(ctx).getBoolean(Prefs.ENABLED, false)) BotService.ensure(ctx)
    }
}
