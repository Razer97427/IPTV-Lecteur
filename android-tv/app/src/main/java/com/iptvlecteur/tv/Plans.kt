package com.iptvlecteur.tv

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/** Rappel ou enregistrement programmé (heures en secondes). */
data class Plan(val id: String, val rec: Boolean, val profile: String, val ch: Item, val title: String, val start: Long, val stop: Long)

object Plans {
    private lateinit var p: SharedPreferences
    val list = mutableStateListOf<Plan>()
    /** Rappel à afficher par-dessus l'app. */
    var due by mutableStateOf<Plan?>(null)
    @Volatile var foreground = false

    fun init(ctx: Context) {
        if (::p.isInitialized) return
        p = ctx.applicationContext.getSharedPreferences("plans", Context.MODE_PRIVATE)
        runCatching {
            val a = JSONArray(p.getString("list", "[]"))
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); list += Plan(o.getString("id"), o.getBoolean("rec"), o.getString("profile"), Library.item(o.getJSONObject("ch")), o.getString("title"), o.getLong("start"), o.getLong("stop")) }
        }
    }

    private fun save() {
        p.edit().putString("list", JSONArray().also { a -> list.forEach { a.put(JSONObject().put("id", it.id).put("rec", it.rec).put("profile", it.profile).put("ch", Library.json(it.ch)).put("title", it.title).put("start", it.start).put("stop", it.stop)) } }.toString()).apply()
    }

    fun recTitle(title: String, ch: Item) = "$title · ${cleanTitle(ch.name)}"
    fun of(ch: Item, x: Programme) = list.firstOrNull { it.ch.id == ch.id && it.start == x.start && it.profile == Profiles.activeId }

    fun add(ctx: Context, ch: Item, x: Programme, rec: Boolean) {
        if (of(ch, x) != null) return
        val pl = Plan(java.util.UUID.randomUUID().toString().take(8), rec, Profiles.activeId, ch, x.title, x.start, x.stop)
        list += pl; save()
        if (Build.VERSION.SDK_INT >= 33) (ctx as? android.app.Activity)?.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        schedule(ctx, pl)
    }

    fun remove(ctx: Context, id: String) {
        list.removeAll { it.id == id }; save()
        ctx.getSystemService(AlarmManager::class.java).cancel(intent(ctx, id))
    }

    private fun intent(ctx: Context, id: String) = PendingIntent.getBroadcast(ctx.applicationContext, id.hashCode(), Intent(ctx.applicationContext, PlanReceiver::class.java).setAction("plan").putExtra("id", id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun schedule(ctx: Context, x: Plan) {
        val at = (x.start - if (x.rec) 30 else 60) * 1000
        if (at <= System.currentTimeMillis()) { fire(ctx, x); return }
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(ctx, x.id))
        else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent(ctx, x.id))
    }

    /** Après un redémarrage ou une mise à jour, Android a oublié les alarmes. */
    fun rearm(ctx: Context) {
        val now = System.currentTimeMillis() / 1000
        if (list.removeAll { it.stop <= now || (!it.rec && it.start <= now) }) save()
        list.toList().forEach { schedule(ctx, it) }
    }

    fun fire(ctx: Context, x: Plan) {
        list.removeAll { it.id == x.id }; save()
        if (x.rec) {
            val i = Intent(ctx, RecordService::class.java).putExtra("plan", JSONObject().put("profile", x.profile).put("ch", Library.json(x.ch)).put("title", x.title).put("stop", x.stop).toString())
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } else if (foreground) due = x
        else {
            notify(ctx, x.id.hashCode(), "${x.title} va commencer", x.ch.name)
            android.widget.Toast.makeText(ctx.applicationContext, "Dans une minute : ${x.title} sur ${x.ch.name}", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    fun build(ctx: Context, title: String, text: String): Notification {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val b = if (Build.VERSION.SDK_INT >= 26) { nm.createNotificationChannel(NotificationChannel("tv", "Rappels et enregistrements", NotificationManager.IMPORTANCE_HIGH)); Notification.Builder(ctx, "tv") } else @Suppress("DEPRECATION") Notification.Builder(ctx)
        return b.setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title).setContentText(text).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
    }
    fun notify(ctx: Context, id: Int, title: String, text: String) { runCatching { ctx.getSystemService(NotificationManager::class.java).notify(id, build(ctx, title, text)) } }
}

class PlanReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        Profiles.init(ctx.applicationContext); Plans.init(ctx)
        if (i.action == "plan") Plans.list.firstOrNull { it.id == i.getStringExtra("id") }?.let { Plans.fire(ctx, it) }
        else if (i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED) Plans.rearm(ctx)
    }
}

/** Garde l'app et le réseau éveillés pendant un enregistrement, même si on quitte l'app. */
class RecordService : Service() {
    private var running = 0
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val o = i?.getStringExtra("plan")?.let { JSONObject(it) }
        val n = Plans.build(this, "Enregistrement en cours", o?.optString("title").orEmpty())
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(7, n)
        Profiles.init(applicationContext); Prefs.init(applicationContext); Downloads.init(applicationContext)
        val prof = Profiles.list.firstOrNull { it.id == o?.optString("profile") }
        if (o == null || prof == null || !prof.ready) { if (running == 0) stopSelf(); return START_NOT_STICKY }
        val ch = Library.item(o.getJSONObject("ch")); val stop = o.getLong("stop") * 1000 + 120_000 // deux minutes de marge
        val left = (stop - System.currentTimeMillis()).coerceAtLeast(60_000)
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iptv:rec").apply { setReferenceCounted(false) }
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iptv:rec").apply { setReferenceCounted(false) }
        }
        wake?.acquire(left + 60_000); wifi?.acquire()
        running++
        Downloads.record(Plans.recTitle(o.getString("title"), ch), prof.api().liveTsUrl(ch), ch.icon, stop) { if (--running == 0) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
        return START_NOT_STICKY
    }

    override fun onDestroy() { runCatching { wake?.release() }; runCatching { wifi?.release() }; super.onDestroy() }
}
