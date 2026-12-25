package org.agentmailbox.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.agentmailbox.app.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID

internal class PostOffice private constructor(private val dir: File,private val context:Context) {
    companion object {
        @Volatile private var instance: PostOffice? = null
        val directState get()=instance?.direct
        val currentGateway get()=instance?.oauth
        val oauthDiagnostic get()=instance?.oauth?.lastFailure()?.name.orEmpty()
        @Synchronized fun get(c: Context) = instance ?: PostOffice(File(c.filesDir,"mailbox-v1"),c.applicationContext).also { instance = it }
        fun filename(id: String, draft: Boolean, jpg: Boolean, at: Instant = Instant.now()): String {
            val time = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss",java.util.Locale.ROOT)
                .withZone(ZoneId.systemDefault()).format(at)
            return "AgentMailbox_"+(if(draft) "Draft_" else "")+time+"_"+UUID.fromString(id).toString().take(8)+
                if(jpg) ".jpg" else ".png"
        }
        fun jpeg(png: ByteArray): ByteArray {
            val bitmap = requireNotNull(BitmapFactory.decodeByteArray(png,0,png.size))
            return try {
                ByteArrayOutputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG,96,it))
                    it.toByteArray()
                }
            } finally { bitmap.recycle() }
        }
    }
    // Shared journal for local confirmation and both protocol bindings.
    val direct=DirectStore(context.getSharedPreferences("controlled-direct",Context.MODE_PRIVATE))
    private val files=FileStore(dir.toPath())
    private val box = Mailbox(files,Clock.systemUTC(),Budget()) { id ->
        id.matches(Regex("(img_|tmp_|mbx_)[a-zA-Z0-9_-]{1,58}"))
    }
    val admin get() = box.admin(Access.Administrator.LOCAL)
    fun listen(c: Context, port: Int, callback: java.util.function.IntConsumer): Loopback {
        return Loopback(box,shares(c),port,callback)
    }
    private fun livePrinter()=Connections.info?.takeIf { Connections.state==Link.ready }
    private fun liveGateway()=oauth?.takeIf { CloudService.running && CloudService.report.let {
        it.state==Edge.online && it.oauth && it.mode=="named"
    } }
    internal var render:(JSONObject)->JSONObject=RenderPage(context)::call
    private fun shares(c:Context)=object : Remote.LocalShares {
        private val prefs=c.applicationContext.getSharedPreferences("local-plate-grants",Context.MODE_PRIVATE)
        override fun prepare(subject:Access.Principal,envelope:Envelope,oauth:Boolean):Remote.Prepared {
            val ticket=if(oauth) direct.arrive(subject.agent().id(),envelope.id,livePrinter(),liveGateway()) else null
            val frozen=try {
                render(JSONObject().put("envelope",JSONObject(String(envelope.bytes())))).also {
                    check(it.has("native")) { "RENDER_UNAVAILABLE" }
                    // Include the candidate C2 bytes in the immutable incoming audit, even
                    // before local approval. Recompute on approval rather than trusting JS.
                    val plate=DevicePlate.pad(Base64.getDecoder().decode(it.getString("native")),
                        Math.multiplyExact(it.getInt("height"),3))
                    it.getJSONObject("layout").put("deviceSha256",Album.sha(plate))
                }
            }
                catch(failure:Exception) {
                    if(ticket!=null) direct.reject(ticket.agent,envelope.id,"RENDER_FAILED")
                    throw failure
                }
            return Remote.Prepared(frozen.toString().toByteArray(),ticket!=null) {
                if(ticket!=null) Connections.io.execute { attempt(ticket,subject,envelope) }
            }
        }
        override fun logicalRows(job:Job?,prepared:Remote.Prepared?):Int {
            job?.approved()?.let { return it.rows() }
            return runCatching {
                val data=prepared?.data() ?: job?.let { files.frozen(it) } ?: return 0
                JSONObject(String(data)).getInt("height")
            }.getOrDefault(0)
        }
        override fun catalog(kind:String)=render(JSONObject().put("kind",kind)).getJSONArray("items").toString().toByteArray()
        override fun thumbnail(id:String,size:Int):Remote.Thumbnail? {
            val item=try {render(JSONObject().put("asset_id",id).put("size",size))}
                catch (_:IllegalArgumentException) {return null}
            return Remote.Thumbnail(Base64.getDecoder().decode(item.getString("packed")),item.getString("revision"),item.getString("hash"))
        }
        override fun physical(snapshot:String)=physicalView(JSONObject().put("id",snapshot))
        override fun geometry(agent:String):Map<String,Any> {
            val enabled=direct.enabled(agent)
            val d=device() ?: return mapOf("connected" to false,"direct" to enabled)
            return mapOf("direct" to enabled,"connected" to (Connections.state==Link.ready),"device_width" to d.printWidthDots,
                "dpi" to d.dpi,"safe_width" to 384*DevicePlate.scale(d),"left" to DevicePlate.margin(d),"right" to DevicePlate.margin(d))
        }
        override fun mayRead(agentId:String,snapshotId:String)=prefs.getString(snapshotId,null)==agentId
        override fun ownerAllowed(snapshotId:String)=!prefs.getBoolean("blocked_"+snapshotId,false)
    }

    @Volatile var oauth:OAuthServer?=null
        private set
    fun forgetHost(host:String)=synchronized(box) {
        check(oauth==null)
        java.nio.file.Files.deleteIfExists(dir.toPath().resolve("sessions-"+Album.sha(("https://"+host).toByteArray())+".json"))
    }
    fun gateway(host:String,named:Boolean):OAuthServer = synchronized(box) {
        oauth?.close()
        OAuthServer(box,files,host,shares(context),named).also { oauth=it }
    }
    fun detach(server:OAuthServer) = synchronized(box) {
        server.close()
        if(oauth===server) { oauth=null;direct.endSession() }
    }
    fun deleteAccount(agent:Access.Agent) = synchronized(box) {
        direct.off(agent.id(),"DELETED")
        admin.delete(agent)
        oauth?.remove(agent)
        val prefs=context.getSharedPreferences("local-plate-grants",Context.MODE_PRIVATE)
        val edit=prefs.edit()
        prefs.all.filterValues { it==agent.id() }.keys.forEach { edit.remove(it) }
        check(edit.commit())
    }

    fun plateOwner(id:String)=entries().first { it.id()==id }.job().owner()
    fun sharePlate(c: Context, id: String, agent: String?) = synchronized(box) {
        val e=entries().first { it.id()==id }
        val owner=e.job().owner()
        require((owner==null || agent==null || agent==owner) && !e.deleted() && e.job().approved()==e.ref())
        if (agent!=null) require(admin.accounts().any { it.agent().id()==agent && it.enabled() })
        val edit=c.getSharedPreferences("local-plate-grants",Context.MODE_PRIVATE).edit()
        if(owner==null) edit.putString(id,agent) else edit.putBoolean("blocked_"+id,agent==null)
        check(edit.commit())
    }

    private fun incoming()=box.jobs().filter { it.owner()!=null && it.state() in listOf(
        JobState.RECEIVED,JobState.AWAITING_CONFIRMATION,JobState.OVER_BUDGET) }
    fun inbox(): JSONObject {
        val list=JSONArray()
        for (j in incoming().take(50)) list.put(JSONObject().put("id",j.id())
            .put("owner",j.owner()).put("state",j.state().name))
        return JSONObject().put("type","inbox").put("items",list)
    }
    private fun incomingJob(req: JSONObject)=incoming().first { it.id()==req.getString("id") }
    fun review(req: JSONObject): JSONObject {
        val job=incomingJob(req)
        val frozen=files.frozen(job)
        return JSONObject().put("frozen",frozen?.let { JSONObject(String(it)) })
            .put("legacyLayout",frozen==null).put("type","review")
            .put("envelope",JSONObject(String(job.envelope().bytes(),Charsets.UTF_8)))
    }
    fun reject(req: JSONObject) { box.cancel(Mailbox.Key.of(incomingJob(req).envelope())) }
    fun confirmIncoming(req: JSONObject) = approveIncoming(req,false)
    private fun approveIncoming(req: JSONObject,automatic:Boolean) {
        sync()
        val job=incomingJob(req)
        val key=Mailbox.Key.of(job.envelope())
        require(req.getString("hash")==key.hash())
        if (dir.usableSpace<8L*1024*1024) throw java.io.IOException("SPACE")
        val frozen=files.frozen(job)?.let { JSONObject(String(it)) }
        if(frozen!=null) require(frozen.optString("native")==req.optString("native") && frozen.getString("packed")==req.getString("packed") && frozen.getInt("height")==req.getInt("height"))
        val details=(frozen ?: req).getJSONObject("layout")
        if (job.envelope().border.name.startsWith("mailbox_border_")) {
            require(details.getString("border_id")==job.envelope().border.name)
            require(details.getString("border_version").let { it.isNotBlank() && it!="none" })
        }
        val blocks=job.envelope().blocks.filter { it.asset()!=null }
        val pins=details.getJSONArray("stickers")
        require(pins.length()==blocks.size)
        val digest=Regex("[0-9a-f]{64}")
        blocks.forEachIndexed { index,block ->
            val pin=pins.getJSONObject(index)
            require(pin.getString("asset_id")==block.asset() && pin.getString("placement")==block.slot().name)
            require(pin.getString("slot_id").isNotBlank() && pin.getString("revision_id").isNotBlank())
            require(pin.getString("content_hash").matches(digest) && pin.getString("bitmap_hash").matches(digest))
            require(pin.getJSONObject("print_style").getInt("recommended_width_dots") in setOf(96,144,192))
        }
        if(frozen!=null) require(details.getJSONArray("stickers").toString()==req.getJSONObject("layout").getJSONArray("stickers").toString())
        val raster=snapshot(req)
        if (job.state()!=JobState.AWAITING_CONFIRMATION)
            check(box.review(key).state()==JobState.AWAITING_CONFIRMATION) { "OVER_BUDGET" }
        val saved=layout(details,raster,job.id(),pixels(req,raster))
        val approval=if(automatic) box.approveDirect(Access.Administrator.LOCAL,key,raster,saved)
            else box.approve(key,raster,false,saved)
        check(approval.report().printable()) { "OVER_BUDGET" }
        // Explicit send from the album is a second, independent local action.
    }
    private val album = box.album()
    private fun entries() = album.entries(box.jobs())
    private fun entry(req: JSONObject) = entries().first { it.id() == req.getString("id") }.also {
        // Only explicit access to a pre-album raster can create missing legacy sidecars.
        // History reads never migrate or rewrite an existing archive.
        if(!it.deleted()) album.migrate(it)
    }
    private fun device() = Connections.info ?: context.getSharedPreferences("c2-device",Context.MODE_PRIVATE)
        .getString("last",null)?.let { DevicePlate.parse(JSONObject(it)) }
    private val profile get() = DevicePlate.profile(device())
    private fun archivedPixels(id:String):ByteArray? {
        val meta=JSONObject(album.layout(id))
        if(meta.optString("adaptation")!=DevicePlate.NATIVE) return null
        return album.device(id).also { check(Album.sha(it)==meta.getString("deviceSha256")) { "PROFILE_CHANGED" } }
    }
    private fun pixels(req:JSONObject,r:Raster):ByteArray? = when(req.optString("action")) {
        "resume","reprint","regenerate" -> archivedPixels(req.getString("id"))
        else -> if(req.has("native")) DevicePlate.pad(Base64.getDecoder().decode(req.getString("native")),r.rows()*3) else null
    }
    private fun project(r:Raster,d:org.agentmailbox.app.c2.C2PrinterInfo,native:ByteArray?):Raster {
        check(r.profile()==DevicePlate.profile(d)) { "PROFILE_CHANGED" }
        return if(native!=null && DevicePlate.scale(d)==3) DevicePlate.native(r,native)
            else DevicePlate.physical(r,d)
    }
    private fun layout(data: JSONObject,r: Raster,job:String,native:ByteArray?,pin:Boolean=true):String {
        val d=device()
        check(DevicePlate.profile(d)==r.profile()) { "PROFILE_CHANGED" }
        val physical=d?.let { project(r,it,native) }
        if(native!=null) {
            DevicePlate.native(r,native)
            val actualHash=Album.sha(native)
            check(!data.has("deviceSha256") || actualHash==data.getString("deviceSha256")) { "PROFILE_CHANGED" }
            if(pin) album.pinDevice(job+"_"+r.snapshotHash(),native)
            data.put("deviceSha256",actualHash)
        }
        return data.put("editorWidthDots",r.width()).put("deviceWidthDots",d?.printWidthDots)
            .put("deviceDpi",d?.dpi).put("adaptation",if(native==null) DevicePlate.LEGACY else DevicePlate.NATIVE)
            .put("scale",d?.let(DevicePlate::scale)).put("offsetDots",d?.let(DevicePlate::margin))
            .put("device",d?.let(DevicePlate::record) ?: JSONObject.NULL)
            .put("physicalRows",physical?.rows()).put("physicalHash",physical?.snapshotHash())
            .put("editorSha256",Album.sha(r.packed())).toString()
    }
    fun proof(req: JSONObject): Raster? {
        sync()
        val r=when(req.getString("action")) {
            "print","approveIncoming" -> snapshot(req)
            "resume","reprint","regenerate" -> {
                val e=entry(req)
                if(req.getString("action")=="resume") album.original(e)
                else adapted(e)
            }
            else -> return null
        }
        val d=device()
        check(r.profile()==DevicePlate.profile(d)) { "PROFILE_CHANGED" }
        req.put("proof",r.snapshotHash()).put("online",Connections.state==Link.ready)
        if(d==null) return r
        val output=project(r,d,pixels(req,r))
        req.put("physicalProof",output.snapshotHash())
        return output
    }
    private fun adapted(e: Album.Entry):Raster {
        val old=album.original(e)
        // Pre-fix archives contain a 1:1 centered physical raster. Recover only
        // those legacy sides. New archives already contain the exact logical bytes.
        val bytes=if(old.width()==DevicePlate.EDITOR) old.packed() else LogicalPlate.extract(old)
        return DevicePlate.logical(bytes,old.rows(),device())
    }
    private fun verified(req:JSONObject,r:Raster):Raster {
        if(req.has("proof")) {
            val d=device()
            check(req.getString("proof")==r.snapshotHash() && r.profile()==DevicePlate.profile(d) &&
                req.getBoolean("online")==(Connections.state==Link.ready)) { "PROFILE_CHANGED" }
            if(d!=null) check(req.getString("physicalProof")==project(r,d,pixels(req,r)).snapshotHash()) { "PROFILE_CHANGED" }
        }
        return r
    }
    fun sync() { box.printer(if(Connections.state == Link.ready) profile else null) }
    fun pending() = box.jobs().count { it.state().pending() && it.approved()!=null }
    private fun snapshot(req: JSONObject): Raster {
        val bytes = Base64.getDecoder().decode(req.getString("packed"))
        return verified(req,DevicePlate.logical(bytes,req.getInt("height"),device()))
    }
    private fun describe(e: Album.Entry) = JSONObject().put("id",e.id()).put("height",e.ref().rows())
        .put("width",e.ref().profile().widthDots()).put("dpi",e.ref().profile().dpi()).put("created",e.created().toString())
        .put("state",e.job().state().name).put("source",if(e.job().owner()==null)"local" else "remote")
        .put("deleted",e.deleted()).put("stage",e.job().stage()).put("ack",e.job().acknowledged())
        .put("approvedBy",e.job().approvedBy()).put("seenAt",e.job().observation()?.at()?.toString())
        .put("note",e.job().observation()?.note())
    fun editArchive(req:JSONObject):JSONObject {
        val e=entries().first { it.id()==req.getString("id") }
        val field=req.getString("field")
        val meta=album.annotate(e,field,req.getString("value"))
        return JSONObject().put("type","archiveSaved").put("id",e.id()).put("field",field)
            .put("value",if(field=="archive_title") meta.title() else meta.note())
    }
    fun history(offset: Int): JSONObject {
        // jobs() captures immutable records under the journal lock. Sidecar I/O is outside.
        val jobs=box.jobs()
        val list=album.entries(jobs)
        val items=JSONArray()
        for(e in list.drop(offset).take(10)) {
            val item=describe(e)
            runCatching {
                val meta=album.annotation(e)
                item.put("archive_title",meta.title()).put("archive_note",meta.note())
            }.onFailure { item.put("archive_title","未命名纸条").put("annotationError",true) }
            if(!e.deleted()) {
                runCatching { item.put("diagnostic",JSONObject(album.diagnostic(e.id()))) }
                runCatching {
                    val layout=JSONObject(album.layout(e.id()))
                    for(key in listOf("renderer_id","font_id","text_metrics","threshold","coverage_threshold","deviceSha256","size","font_status"))
                        if(layout.has(key)) item.put(key,layout.get(key))
                    if(layout.has("physicalHash")) item.put("physicalRows",layout.getInt("physicalRows"))
                        .put("physicalDpi",layout.getInt("deviceDpi")).put("adaptation",layout.optString("adaptation"))
                }
                try {
                    val bytes=album.thumbnail(e)
                    item.put("thumb",Base64.getEncoder().encodeToString(bytes)).put("rows",bytes.size/96)
                } catch (_:Exception) { item.put("thumbMissing",true) }
            }
            items.put(item)
        }
        return JSONObject().put("type","history").put("items",items).put("more",offset+10<list.size)
            .put("pending",jobs.count { it.state().pending() && it.approved()!=null })
    }
    // Reproduce the sent raster from the pinned logical pixels and original profile,
    // never from the currently connected device or the latest editor assets.
    fun physicalView(req:JSONObject):Raster {
        val e=entry(req)
        val r=album.original(e)
        val layout=JSONObject(album.layout(e.id()))
        check(layout.getString("adaptation") in setOf(DevicePlate.LEGACY,DevicePlate.NATIVE))
        val d=DevicePlate.parse(layout.getJSONObject("device"))
        return project(r,d,archivedPixels(e.id())).also {
            check(it.snapshotHash()==layout.getString("physicalHash")) { "PROFILE_CHANGED" }
        }
    }
    fun view(req: JSONObject): JSONObject {
        val e = entry(req)
        return describe(e).put("type","view").put("packed",Base64.getEncoder().encodeToString(album.original(e).packed()))
    }
    fun export(req: JSONObject, jpg: Boolean): Pair<String,ByteArray> {
        val saved = if(req.has("id")) entry(req) else null
        val id = saved?.job()?.id() ?: UUID.randomUUID().toString()
        val png = if(saved!=null && req.optBoolean("device")) {
            val physical=physicalView(req)
            PreviewPng.encode(Mailbox.Preview(Mailbox.Key.of(saved.job().envelope()),physical))
        } else if(saved!=null) album.png(saved.id()) else {
            // Save the same frozen 1-bit rows as the draft proof, even without a paired C2.
            val logical = Raster(Budget.Profile(384,203,"draft"),req.getInt("height"),Base64.getDecoder().decode(req.getString("packed")))
            val raster = pixels(req,logical)?.let { DevicePlate.native(logical,it) } ?: logical
            PreviewPng.encode(Mailbox.Preview(Mailbox.Key(id,raster.snapshotHash()),raster))
        }
        return filename(id,saved==null,jpg) to if(jpg) jpeg(png) else png
    }
    fun references(req: JSONObject): String {
        val e = entry(req)
        check(!e.job().state().pending() && e.job().state()!=JobState.SENDING) { "ACTIVE_JOB" }
        val list = entries()
        val links = list.count { it.job().envelope().reprintOf == e.job().id() }
        val same = list.count { it.ref() == e.ref() && !it.deleted() }
        return "草稿引用 0 · 同点阵成品 $same · 关联重印 $links。删除本项电子图片？任务记录将保留。"
    }
    fun delete(req: JSONObject) = box.removeImage(Access.Administrator.LOCAL,entry(req).id())
    fun paper(req: JSONObject) {
        val e=entry(req)
        require(e.ref()==e.job().approved())
        box.observePaper(Mailbox.Key.of(e.job().envelope()),req.optString("note"))
    }
    private fun approve(e: Envelope, raster: Raster, layout: String) {
        if(dir.usableSpace < 8L*1024*1024) throw java.io.IOException("SPACE")
        check(box.jobs().none { it.id()==e.id }) { "REPLAY" }
        val key = Mailbox.Key.of(e)
        val budget = Budget()
        check(budget.finalCheck(e,budget.hard(),raster).printable()) { "OVER_BUDGET" }
        box.draft(e)
        box.submitDraft(key)
        box.review(key)
        check(box.approve(key,raster,false,layout).report().printable()) { "OVER_BUDGET" }
        if(Connections.state == Link.ready) dispatch(key,raster)
    }
    // Runs exactly once, only from the successful first journal commit on this process.
    private fun attempt(t:DirectStore.Ticket,p:Access.Principal,e:Envelope) {
        val key=Mailbox.Key.of(e)
        try {
            var send:(()->Unit)?=null
            synchronized(box) {
                val job=box.local(key)
                if(job.state()!=JobState.RECEIVED || liveGateway()?.currentSubmit(p)!=true) {
                    direct.reject(t.agent,e.id,"AUTH_OR_STALE")
                    return
                }
                val data=JSONObject(String(checkNotNull(files.frozen(job))))
                    .put("id",e.id).put("hash",e.hash)
                val d=livePrinter()
                if(d==null || d!==t.connection) {
                    direct.reject(t.agent,e.id,"DISCONNECTED")
                    return
                }
                val raster=snapshot(data)
                val length=raster.rows()*DevicePlate.scale(d)*25.4/d.dpi
                if(!direct.reserve(t,e.id,d,liveGateway(),length,e.blocks.count { it.asset()!=null })) return
                direct.claim(t,e.id,livePrinter(),liveGateway()) {
                    check(liveGateway()?.currentSubmit(p)==true)
                    approveIncoming(data,true)
                    direct.approved(t)
                    check(direct.enabled(t.agent))
                    check(livePrinter()===d && liveGateway()===t.gateway && liveGateway()?.currentSubmit(p)==true)
                    send=claimSend(key,raster)
                }
            }
            // Release both locks before blocking Bluetooth I/O. SENDING is already durable.
            send?.invoke()
        } catch (_:Exception) {
            runCatching { direct.reject(t.agent,e.id,"HALTED") }
        }
    }
    private fun dispatch(key:Mailbox.Key,raster:Raster) = claimSend(key,raster).invoke()
    private fun claimSend(key: Mailbox.Key, raster: Raster):()->Unit {
        // Validate the archived projection before the irreversible SENDING transition.
        val id=key.id()+"_"+raster.snapshotHash()
        val physical=project(raster,checkNotNull(Connections.info),archivedPixels(id))
        check(JSONObject(album.layout(id)).getString("physicalHash")==physical.snapshotHash()) { "PROFILE_CHANGED" }
        val dispatch = box.start(key,raster)
        return {
            try {
                check(dispatch.snapshot()==raster)
                val trace=org.agentmailbox.app.c2.SendTrace(key.id().take(8),physical.profile().revision(),raster.rows())
                try { Connections.send(physical,trace) }
                finally {
                    // Diagnostic failures must not change a transport outcome.
                    runCatching { album.diagnostic(id,JSONObject(trace.fields).toString()) }
                }
                box.deviceAck(key)
            } catch (_:Exception) { box.lost(key) }
        }
    }
    fun print(req: JSONObject) {
        sync()
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        if(req.has("id")) {
            val e = entry(req)
            val r = verified(req,if(req.getString("action")=="resume") album.original(e) else adapted(e))
            if(req.getString("action")=="regenerate") {
                val key=Mailbox.Key.of(e.job().envelope())
                check(box.approve(key,r,false,layout(JSONObject(album.layout(e.id())),r,key.id(),pixels(req,r))).report().printable())
                return
            }
            if(req.getString("action")=="resume") {
                check(Connections.state==Link.ready) { "OFFLINE" }
                dispatch(Mailbox.Key.of(e.job().envelope()),r)
            } else {
                val copy = e.job().envelope().reprint(now,now.plusSeconds(86400))
                val layout = layout(JSONObject(album.layout(e.id())).put("original_snapshot_id",e.id()),r,copy.id,pixels(req,r))
                approve(copy,r,layout)
            }
            return
        }
        val layout = req.getJSONObject("layout")
        require(layout.getBoolean("body_present"))
        val r = snapshot(req)
        val intent=req.optString("intent",UUID.randomUUID().toString())
        check(box.jobs().none { it.id()==intent }) { "REPLAY" }
        require(req.has("native"))
        val native=checkNotNull(pixels(req,r))
        val details = layout(layout,r,intent,native,false)
        // Local seal commits to all final parameters without extending the v1 wire schema.
        val wire = JSONObject().put("schema_version",1).put("job_id",intent)
            .put("source","manual").put("created_at",now.toString()).put("expires_at",now.plusSeconds(86400).toString())
            .put("template_id",layout.getString("template_id")).put("border","none")
            .put("sender_hint",Album.sha((details+r.snapshotHash()).toByteArray()))
            .put("blocks",req.getJSONArray("blocks"))
        val envelope=Envelope.seal(wire.toString().toByteArray())
        val budget=Budget()
        check(budget.finalCheck(envelope,budget.hard(),r).printable()) { "OVER_BUDGET" }
        album.pinDevice(intent+"_"+r.snapshotHash(),native)
        approve(envelope,r,details)
    }
}
