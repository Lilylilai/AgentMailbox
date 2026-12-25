package org.agentmailbox.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import org.agentmailbox.app.core.Loopback
import java.io.IOException
import java.net.BindException
import java.util.concurrent.Executors

class MailboxRemoteService : Service() {
    companion object {
        private const val CHANNEL="local-inbox"
        private const val START="mailbox.local.START"
        private const val STOP="mailbox.local.STOP"
        internal fun prefs(c: Context)=c.getSharedPreferences("local-interface",Context.MODE_PRIVATE)
        internal fun port(c: Context)=prefs(c).getInt("port",Loopback.DEFAULT_PORT)
        @Volatile internal var current=LocalState.stopped
            private set
        @Volatile internal var lastRequest=0L
            private set
        @Volatile internal var failure=""
            private set
        private var initialized=false
        @Synchronized internal fun recover(c: Context) {
            if (initialized) return
            initialized=true
            if (prefs(c).getBoolean("interrupted",false)) {
                current=LocalState.crashed
                failure="上次服务意外中断，请手动重启"
            }

        }
        internal fun denied() {
            if (current!=LocalState.listening) {
                current=LocalState.permission_error
                failure="请允许通知并在应用前台启动"
            }
        }
        internal fun control(c: Activity, start: Boolean) {
            recover(c)
            if (start && current in listOf(LocalState.starting,LocalState.stopping,LocalState.listening)) return
            if (!start && current !in listOf(LocalState.starting,LocalState.listening)) return
            current=if (start) LocalState.starting else LocalState.stopping
            try {
                val command=Intent(c,MailboxRemoteService::class.java).setAction(if(start) START else STOP)
                if(start) checkNotNull(c.startForegroundService(command)) else checkNotNull(c.startService(command))
            } catch (_: RuntimeException) {
                if (start) denied() else {
                    c.stopService(Intent(c,MailboxRemoteService::class.java))
                }
            }
        }
    }
    private val worker=Executors.newSingleThreadExecutor()
    @Volatile private var closed=false
    @Volatile private var active: Loopback?=null
    override fun onBind(intent: Intent?): IBinder?=null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        recover(this)
        if (intent?.action!=START || current==LocalState.stopping) {
            finishService(LocalState.stopped,"")
            return START_NOT_STICKY
        }
        if (closed || active!=null) return START_NOT_STICKY
        try {
            val nm=getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(NotificationChannel(CHANNEL,"本机收件",NotificationManager.IMPORTANCE_LOW))
            check(nm.areNotificationsEnabled() && nm.getNotificationChannel(CHANNEL).importance!=NotificationManager.IMPORTANCE_NONE)
            val open=PendingIntent.getActivity(this,0,Intent(this,MailboxActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE)
            val notification=Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.mailbox_mark)
                .setContentTitle("Agent Mailbox · 本机收件").setContentText("仅限本机 · 打开应用后可在连接页停止")
                .setOngoing(true).setContentIntent(open).build()
            startForeground(61,notification)
        } catch (_: RuntimeException) {
            finishService(LocalState.permission_error,"请检查通知和前台服务权限")
            return START_NOT_STICKY
        }
        current=LocalState.starting
        failure=""
        Providers.local.start()
        worker.execute { runListener() }
        return START_NOT_STICKY
    }

    private fun runListener() {
        try {
            synchronized(this) {
                if (closed) return
                prefs(this).edit().putBoolean("interrupted",true).apply()
            }
            val office=PostOffice.get(this)
            for (attempt in 0..2) {
                if (closed) return
                try {
                    office.listen(this,port(this)) { code ->
                        if (!closed) {
                            lastRequest=System.currentTimeMillis()
                            if (code>=400) failure="HTTP $code"
                        }
                    }.use { server ->
                        synchronized(this) {
                            if (closed || current==LocalState.stopping) return
                            active=server
                            check(server.listening())
                            if (attempt>0) failure="上次监听中断，已恢复"
                            current=LocalState.listening
                        }
                        server.serve()
                        if (!closed) throw IOException()
                    }
                    return
                } catch (conflict: BindException) { throw conflict }
                catch (io: IOException) {
                    synchronized(this) {
                        if (closed || current==LocalState.stopping) return
                        active=null
                        current=LocalState.starting
                        failure="监听中断，正在重试"
                    }
                    if (attempt==2) throw io
                    Thread.sleep(500L shl attempt)
                }
            }
        } catch (e: Exception) {
            android.os.Handler(mainLooper).post {
                if (!closed) when (e) {
                    is BindException -> finishService(LocalState.port_conflict,"端口被占用，请修改端口")
                    is SecurityException -> finishService(LocalState.permission_error,"监听权限不足")
                    else -> finishService(LocalState.error,"无法启动或维持本机服务")
                }
            }
        }
    }

    @Synchronized private fun finishService(outcome: LocalState, reason: String) {
        if (closed) return
        closed=true
        current=LocalState.stopping
        Providers.local.stop()
        active?.close()
        active=null
        // A close can wake accept before the OS has released the listening port.
        // Publish the terminal state only after serve (or an in-flight bind) has unwound.
        val main=android.os.Handler(mainLooper)
        worker.execute {
            main.post {
                failure=reason
                current=outcome
            }
        }
        worker.shutdown()
        prefs(this).edit().putBoolean("interrupted",false).apply()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() {
        finishService(LocalState.stopped,"")
        super.onDestroy()
    }
}
