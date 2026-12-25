package org.agentmailbox.app

import android.content.SharedPreferences
import org.json.JSONObject
import java.time.*
import java.util.UUID

/** Only immutable tickets held by the current submission can reach reserve/claim.
 * No tickets, pending jobs or queue cursors are reconstructed from preferences. */
internal class DirectStore(private val prefs:SharedPreferences, private val clock:Clock=Clock.systemDefaultZone()) {
    data class Limits(val mm:Int,val perDay:Int,val images:Int,val quietFrom:Int,val quietTo:Int,val stickers:Boolean) {
        init { require(mm in 1..350 && perDay in 1..50 && images in 0..3 && quietFrom in 0..23 && quietTo in 0..23) }
        fun quiet(hour:Int)=if(quietFrom<=quietTo) hour in quietFrom until quietTo else hour>=quietFrom || hour<quietTo
    }
    class Ticket(val agent:String,val jobId:String,val version:String,val connection:Any,val gateway:Any,val at:Instant) {
        internal var reserved=false
        internal var consumed=false
    }
    private val session=UUID.randomUUID().toString()
    private var stopped=false
    private fun now()=clock.instant()
    private fun minute()=ZonedDateTime.now(clock)
    private fun day()=minute().toLocalDate().toEpochDay()
    private fun read(agent:String)=prefs.getString("policy.$agent",null)?.let { JSONObject(it) }
    private fun limits(p:JSONObject)=Limits(p.getInt("mm"),p.getInt("count"),p.getInt("images"),
        p.getInt("from"),p.getInt("to"),p.getBoolean("stickers"))
    private fun agents()=prefs.all.keys.filter { it.startsWith("policy.") }.map { it.substringAfter('.') }
    private fun record(edit:SharedPreferences.Editor,agent:String,event:String,id:String="") {
        val n=prefs.getLong("audit",0)+1
        val line=now().toString()+" "+agent+" "+event+" "+id.take(8)
        if(!edit.putLong("audit",n).putString("event."+(n%256),line).commit()) {
            stopped=true
            throw java.io.IOException("AUDIT")
        }
    }
    @Synchronized fun audit()=prefs.getLong("audit",0).let { n ->
        (n downTo maxOf(1L,n-39)).mapNotNull { prefs.getString("event."+(it%256),null) }
    }
    @Synchronized fun set(agent:String,minutes:Int,l:Limits) {
        require(minutes in listOf(-1,0,15,60))
        val p=JSONObject().put("version",UUID.randomUUID().toString()).put("mode",minutes)
            .put("session",session).put("start",now().toEpochMilli())
            .put("mm",l.mm).put("count",l.perDay).put("images",l.images)
            .put("from",l.quietFrom).put("to",l.quietTo).put("stickers",l.stickers)
        record(prefs.edit().putString("policy.$agent",p.toString()),agent,"ON_$minutes")
        stopped=false
    }
    @Synchronized fun off(agent:String,why:String="OFF") {
        record(prefs.edit().remove("policy.$agent"),agent,why)
    }
    @Synchronized fun stop() {
        stopped=true
        val edit=prefs.edit()
        agents().forEach {edit.remove("policy.$it")}
        record(edit,"*","EMERGENCY_STOP")
    }
    @Synchronized fun endSession() {
        agents().filter {read(it)?.optInt("mode")==0}.forEach {off(it,"SESSION_END")}
    }
    private fun live(agent:String):JSONObject? {
        if(stopped) return null
        val p=read(agent) ?: return null
        val mode=p.getInt("mode")
        val elapsed=now().toEpochMilli()-p.getLong("start")
        if(elapsed<0 || mode==0 && p.getString("session")!=session || mode>0 && elapsed>=mode*60000L) {
            off(agent,"EXPIRED")
            return null
        }
        return p
    }
    @Synchronized fun enabled(agent:String)=live(agent)!=null
    @Synchronized fun active()=agents().count {live(it)!=null}
    @Synchronized fun description(agent:String):String {
        val p=live(agent) ?: return "关闭"
        val l=limits(p)
        val expiry=when(val mode=p.getInt("mode")) {
            0 -> "本次会话"
            -1 -> "长期"
            else -> "至 "+Instant.ofEpochMilli(p.getLong("start")+mode*60000L).atZone(clock.zone).toLocalTime().withSecond(0).withNano(0)
        }
        return "$expiry · ${l.mm} mm · 每日 ${l.perDay} 封 · ${l.images} 图 · 静音 ${l.quietFrom}–${l.quietTo} 时 · 表情"+if(l.stickers)"允许" else "禁止"
    }
    @Synchronized fun approved(t:Ticket) {
        record(prefs.edit(),t.agent,"DIRECT_APPROVED",t.jobId)
    }
    @Synchronized fun reject(agent:String,id:String,why:String) { record(prefs.edit(),agent,why,id) }
    @Synchronized fun arrive(agent:String,id:String,connection:Any?,gateway:Any?):Ticket? {
        val p=live(agent)
        val reason=when {
            p==null -> "OFF"
            connection==null -> "OFFLINE"
            gateway==null -> "SERVICE"
            limits(p).quiet(minute().hour) -> "QUIET"
            else -> null
        }
        if(reason!=null) { reject(agent,id,reason);return null }
        return Ticket(agent,id,p!!.getString("version"),connection!!,gateway!!,now())
    }
    private fun current(t:Ticket,connection:Any?,gateway:Any?):JSONObject? {
        val p=live(t.agent) ?: return null
        val age=Duration.between(t.at,now())
        if(age.isNegative || age>=Duration.ofSeconds(15) || t.version!=p.getString("version") ||
            connection!==t.connection || gateway!==t.gateway || limits(p).quiet(minute().hour)) return null
        return p
    }
    // Debit before approval. Ambiguous crashes consume a slot, never replay on boot.
    @Synchronized fun reserve(t:Ticket,id:String,connection:Any?,gateway:Any?,lengthMm:Double,images:Int):Boolean {
        val agent=t.agent
        val p=current(t,connection,gateway)
        val l=p?.let(::limits)
        val today=day()
        val old=prefs.getLong("day.$agent",today)
        val used=if(today==old) prefs.getInt("used.$agent",0) else 0
        val reason=when {
            l==null || id!=t.jobId || t.reserved -> "STALE"
            lengthMm !in 0.0..l.mm.toDouble() -> "LENGTH"
            images>l.images || images>0 && !l.stickers -> "ASSETS"
            old>today || used>=l.perDay -> "QUOTA"
            else -> null
        }
        if(reason!=null) { reject(agent,id,reason);return false }
        record(prefs.edit().putLong("day.$agent",today).putInt("used.$agent",used+1),agent,"RESERVED",id)
        t.reserved=true
        return true
    }
    @Synchronized fun claim(t:Ticket,id:String,connection:Any?,gateway:Any?,start:()->Unit) {
        if(current(t,connection,gateway)==null || t.jobId!=id || !t.reserved || t.consumed) {
            reject(t.agent,id,"STOP_BEFORE_SEND")
            return
        }
        t.consumed=true
        start()
    }
}
