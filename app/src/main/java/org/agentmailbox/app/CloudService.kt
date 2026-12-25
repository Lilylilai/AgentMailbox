package org.agentmailbox.app

import android.app.*
import android.content.*
import android.net.*
import android.os.*
import org.agentmailbox.app.core.*
import java.io.File
import java.net.URL
import java.util.concurrent.*
import javax.net.ssl.HttpsURLConnection

internal enum class Edge { not_configured, stopped, starting, registered, online, degraded, auth_error,
    route_error, network_down, exited, permission_error, port_conflict, stopping }

internal data class EdgeReport(val state:Edge=Edge.not_configured,val mode:String="quick",
    val url:String="",val last:Long=0,val changed:Boolean=false,val oauth:Boolean=false)

internal class CloudService : Service() {
    companion object {
        @Volatile var report=EdgeReport()
            private set
        @Volatile var running=false
            private set
        @Volatile var lastRequest=0L
            private set
        @Volatile private var active:CloudService?=null
        const val RECONNECT="mailbox.cloud.RECONNECT"
        const val QUICK="mailbox.cloud.QUICK"
        const val NAMED="mailbox.cloud.NAMED"
        const val STOP="mailbox.cloud.STOP"
        fun request(a:Activity,action:String) {
            val i=Intent(a,CloudService::class.java).setAction(action)
            try {
                if(action==STOP) active?.requestStop()
                else a.startForegroundService(i)
            } catch(_:RuntimeException) {
                if(action!=STOP) report=EdgeReport(Edge.permission_error)
            }
        }
    }
    private val executor=Executors.newSingleThreadScheduledExecutor()
    @Volatile private var closed=false
    @Volatile private var process:java.lang.Process?=null
    private var socket:Loopback?=null
    private var origin:Origin?=null
    private var gateway:OAuthServer?=null
    private var edge=false
    private var backoff=1
    private var mode="quick"
    private var host=""
    private var generation=0
    private var started=0L
    private var until=0L
    private var retryAt=0L
    private var launchedAt=0L
    private var route=false
    private var checking=false
    private val handler=Handler(Looper.getMainLooper())

    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,id:Int):Int {
        if (closed) return START_NOT_STICKY
        if (started!=0L) {
            if(intent?.action==RECONNECT) enqueue {
                drop()
                if(mode=="quick") host=""
                retryAt=0L;backoff=1
                publish(Edge.starting)
                tick()
            }
            return START_NOT_STICKY
        }
        if(intent?.action==NAMED) {
            mode="named"
            val vault=TunnelVault(this)
            host=vault.hostname
            if(!vault.configured || !TunnelVault.valid(host) || !oauthReady()) {
                finish(Edge.not_configured);return START_NOT_STICKY
            }
        } else if(intent?.action!=QUICK) { stopSelf(); return START_NOT_STICKY }
        try {
            val nm=getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(NotificationChannel("remote","Cloudflare 远程入口",NotificationManager.IMPORTANCE_LOW))
            check(nm.areNotificationsEnabled() && nm.getNotificationChannel("remote").importance!=NotificationManager.IMPORTANCE_NONE)
            val open=PendingIntent.getActivity(this,62,Intent(this,MailboxActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE)
            startForeground(62,Notification.Builder(this,"remote").setSmallIcon(R.drawable.mailbox_mark)
                .setOngoing(true).setContentTitle("Agent Mailbox · Cloudflare").setContentText("远程入口运行中 · 打开连接页可停止")
                .setContentIntent(open).build())
        } catch(_:Exception) { finish(Edge.permission_error);return START_NOT_STICKY }
        started=SystemClock.elapsedRealtime().coerceAtLeast(1)
        until=if(mode=="named") Long.MAX_VALUE else started+15*60_000
        report=EdgeReport(Edge.starting,mode)
        active=this
        running=true
        getSharedPreferences("cloud",0).edit().putBoolean("interrupted",true).apply()
        executor.scheduleWithFixedDelay({ if(!closed) runCatching { tick() }.onFailure { finish(Edge.exited) } },0,4,TimeUnit.SECONDS)
        return START_NOT_STICKY
    }
    @Volatile private var stopping=false
    private fun requestStop() {
        if(closed || stopping) return
        stopping=true
        report=report.copy(state=Edge.stopping,url="",oauth=false)
        enqueue { finish(Edge.stopped) }
    }
    private fun network():Boolean {
        val cm=getSystemService(ConnectivityManager::class.java)!!
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
    }
    @Synchronized private fun publish(state:Edge) {
        if(!closed && !stopping) report=report.copy(state=state,url=if(host.isEmpty()) "" else "https://$host/mcp",
            last=if(state==Edge.online && report.state!=state) System.currentTimeMillis() else report.last)
    }
    private fun tick() {
        if (stopping) return
        if(SystemClock.elapsedRealtime()>=until) { finish(Edge.stopped);return }
        if(!network()) { publish(Edge.network_down);return }
        val now=SystemClock.elapsedRealtime()
        if(process==null) { if(now>=retryAt) launch();return }
        if(mode=="named" && (!edge || !route) && now-launchedAt>90000) {
            if(edge && !route) finish(Edge.route_error) else exited()
            return
        }
        if(!edge || !route || host.isEmpty() || checking) return
        val cap=origin ?: return
        val epoch=generation
        val url="https://$host"+cap.health()
        checking=true
        Thread({
            val ok=runCatching {
                val c=URL(url).openConnection() as HttpsURLConnection
                try {
                    c.connectTimeout=6000;c.readTimeout=6000;c.useCaches=false;c.instanceFollowRedirects=false
                    c.responseCode==200 && c.inputStream.bufferedReader().use {
                        val v=CharArray(44);var n=0;while(n<44) { val got=it.read(v,n,44-n);if(got<0) break;n+=got }
                        n==43 && cap.verified(String(v,0,n))
                    }
                } finally { c.disconnect() }
            }.getOrDefault(false)
            enqueue {
                if(epoch==generation && !closed) {
                    checking=false
                    if(ok) backoff=1
                    publish(if(!network()) Edge.network_down else if(ok) Edge.online else Edge.degraded)
                }
            }
        },"mailbox-probe").start()
    }
    private fun enqueue(action:()->Unit) {
        try { executor.execute { if(!closed) runCatching(action).onFailure { finish(Edge.exited) } } }
        catch(_:RejectedExecutionException) {}
    }
    @Synchronized private fun launch() {
        if(closed || stopping) return
        val cap=Origin()
        val listener=try { Loopback(cap) } catch(_:java.net.BindException) { finish(Edge.port_conflict);return }
        socket=listener
        origin=cap
        val epoch=++generation
        launchedAt=SystemClock.elapsedRealtime()
        route=mode=="quick"
        if(mode=="named") attach()
        val args=listOf(File(applicationInfo.nativeLibraryDir,"libcloudflared.so").absolutePath,
            "tunnel","--no-autoupdate","--metrics","127.0.0.1:0","--protocol","http2")+
            if(mode=="named") listOf("run") else listOf("--url","http://127.0.0.1:18766")
        val pb=ProcessBuilder(args).directory(noBackupFilesDir)
        pb.environment().apply {
            clear();put("HOME",noBackupFilesDir.absolutePath);put("TMPDIR",cacheDir.absolutePath)
            put("GODEBUG","netdns=cgo")
        }
        pb.redirectError(File("/dev/null"))
        val child=pb.start()
        process=child
        val credential=try { if(mode=="named") TunnelVault(this).open(host) else byteArrayOf() }
        catch(_:Exception) { finish(Edge.auth_error);return }
        try {
            child.outputStream.apply {
                write((cap.pipe()+" "+host+" ").toByteArray())
                write(credential); write(10);flush()
            }
        } finally { credential.fill(0) }
        Thread({
            runCatching { listener.serve() }
            enqueue { if(epoch==generation) finish(Edge.exited) }
        },"mailbox-origin").start()
        watch(child,epoch)
        publish(Edge.starting)
    }
    private fun watch(child:java.lang.Process,epoch:Int) {
        Thread({
            try {
                child.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> enqueue { if(!stopping && epoch==generation) event(line) } }
                }
            } catch (_:java.io.IOException) {
                // Closing a child pipe can throw instead of returning EOF on Android.
                // Never let the reader terminate the app's process.
            } finally {
                enqueue { if(!stopping && epoch==generation) exited() }
            }
        },"mailbox-events").start()
    }
    private fun event(line:String) {
        when {
            line=="EDGE" -> { edge=true;publish(Edge.registered) }
            line=="ROUTE" -> route=true
            line=="INVALID_ROUTE" -> finish(Edge.route_error)
            line=="AUTH" -> finish(Edge.auth_error)
            mode=="quick" && line.matches(Regex("URL https://[a-z0-9-]+[.]trycloudflare[.]com")) -> {
                host=line.substringAfter("https://")
                report=report.copy(changed=getSharedPreferences("cloud",0).getString("previous",host)!=host)
                getSharedPreferences("cloud",0).edit().putString("previous",host).apply()
                attach()
                publish(if(edge) Edge.registered else Edge.starting)
            }
        }
    }
    @Synchronized private fun attach() {
        check(!closed)
        val server=PostOffice.get(this).gateway(host,mode=="named")
        gateway=server
        origin!!.attach(host) { req ->
            server.handle(req).also { lastRequest=System.currentTimeMillis() }
        }
        report=report.copy(oauth=true)
    }
    private fun oauthReady()=TunnelVault(this).configured
    private fun exited() {
        if(mode!="named") { finish(Edge.exited);return }
        drop()
        retryAt=SystemClock.elapsedRealtime()+backoff*1000L
        backoff=(backoff*2).coerceAtMost(60)
        publish(Edge.exited)
    }
    @Synchronized private fun drop() {
        generation++
        runCatching { origin?.close() }
        runCatching { socket?.close() }
        origin=null;socket=null
        gateway?.let { runCatching { PostOffice.get(this).detach(it) } }
        gateway=null
        report=report.copy(oauth=false)
        process?.let { p -> runCatching { p.outputStream.close() };runCatching { p.destroyForcibly() } }
        process=null;checking=false;edge=false;route=false
    }
    @Synchronized private fun finish(state:Edge) {
        if(closed)return
        closed=true
        drop()
        executor.shutdown()
        if(active===this) active=null
        report=report.copy(state=if(stopping) Edge.stopped else state,url="",oauth=false)
        running=false
        getSharedPreferences("cloud",0).edit().putBoolean("interrupted",false).apply()
        handler.post {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            if(active==null) stopSelf()
        }
    }
    override fun onDestroy() {
        finish(Edge.stopped)
        super.onDestroy()
    }
}
