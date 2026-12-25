package org.agentmailbox.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import org.agentmailbox.app.core.Access.*
import org.agentmailbox.app.core.Budget
import org.agentmailbox.app.core.LocalAdmin
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** The trusted UI requests a native dialog. Neither credentials nor authority cross the web port. */
internal class LocalControls(private val activity: Activity, private val publish: (JSONObject)->Unit) {
    private val prefs=MailboxRemoteService.prefs(activity)
    private val service=MailboxRemoteService
    private val defaultGrant=setOf(Right.PROFILE,Right.SUBMIT,Right.PREVIEW,Right.QUERY_OWN)
    private var secret: AlertDialog?=null
    private var visible=false
    private var last=0L
    private val ui=Handler(Looper.getMainLooper())
    fun endpoint(): JSONObject {
        val active=CloudService.running
        val cloud=CloudService.report
        val mode=if(active) cloud.mode else selected
        val configured=mode=="quick" || vault.configured
        val edge=when {
            !configured -> Edge.not_configured
            active -> cloud.state
            cloudPrefs.getBoolean("interrupted",false) -> Edge.exited
            mode!=cloud.mode || cloud.state==Edge.not_configured -> Edge.stopped
            else -> cloud.state
        }
        val base=when {
            active -> cloud.url
            else -> ""
        }
        val gateway=PostOffice.currentGateway?.takeIf { active && mode=="named" }
        return JSONObject().put("type","endpoint")
            .put("bearerURL",gateway?.publicBearerUrl().orEmpty())
            .put("bearerOn",gateway?.publicBearerEnabled()==true).put("local",service.current.name)
            .put("direct",runCatching { PostOffice.directState?.active() }.getOrNull())
            .put("port",service.port(activity)).put("last",service.lastRequest).put("error",service.failure)
            .put("provider",remote.providerId).put("display",remote.displayName)
            .put("exposure",edge.name).put("base",base).put("mode",mode).put("running",active)
            .put("oauth",active && cloud.oauth).put("changed",active && cloud.changed)
            .put("oauthDiagnostic",if(active && cloud.oauth) PostOffice.oauthDiagnostic else "")
            .put("edgeLast",if(cloud.mode==mode) cloud.last else 0L)
    }
    private val tick=object: Runnable {
        override fun run() {
            if (!visible) return
            publish(endpoint())
            val seen=maxOf(service.lastRequest,CloudService.lastRequest)
            if (last!=seen) { last=seen; refreshInbox() }
            ui.postDelayed(this,900)
        }
    }
    fun resume() { service.recover(activity); visible=true; ui.removeCallbacks(tick); tick.run() }
    fun pause() { visible=false; ui.removeCallbacks(tick); secret?.dismiss() }
    private fun allowed()=visible && !activity.isDestroyed && !activity.isFinishing &&
        activity.getSystemService(KeyguardManager::class.java)?.isDeviceLocked==false
    private fun notifyUser(text: String) = Toast.makeText(activity,text,Toast.LENGTH_SHORT).show()
    private fun dialog()=AlertDialog.Builder(activity).setNegativeButton("取消",null)
    private fun confirm(label: String, run: ()->Unit) {
        dialog().setMessage(label).setPositiveButton("确认") { _,_ -> if (allowed()) run() }.show()
    }
    private fun input(title: String, value: String="", number: Boolean=false, run:(String)->Unit) {
        val field=EditText(activity).apply {
            isSingleLine=true
            if (number) inputType=InputType.TYPE_CLASS_NUMBER
            setText(value)
        }
        dialog().setTitle(title).setView(field).setPositiveButton("确定") { _,_ ->
            if (allowed()) runCatching { run(field.text.toString().trim()) }.onFailure { notifyUser("格式不正确，未保存") }
        }.show()
    }
    private fun work(block: (PostOffice)->Unit) {
        Connections.io.execute {
            try { block(PostOffice.get(activity.applicationContext)) }
            catch (_: Exception) { ui.post { if (visible) notifyUser("未完成，请检查账户、任务及存储状态") } }
        }
    }
    fun refreshInbox()=work { publish(it.inbox()) }
    fun refresh() {
        if (!visible) return
        ui.removeCallbacks(tick)
        tick.run()
        work { office ->
            val list=JSONArray()
            for (a in office.admin.accounts()) list.put(JSONObject().put("id",a.agent().id())
                .put("name",a.displayName()).put("enabled",a.enabled()))
            publish(JSONObject().put("type","accounts").put("items",list))
            publish(office.inbox())
        }
    }
    private fun copy(value: String, sensitive: Boolean=false) {
        val cm=activity.getSystemService(ClipboardManager::class.java) ?: return
        val label="Mailbox-"+UUID.randomUUID()
        val clip=ClipData.newPlainText(label,value)
        if (sensitive) clip.description.extras=PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE",true)
        }
        cm.setPrimaryClip(clip)
        if (sensitive) ui.postDelayed({
            runCatching {
                if (cm.primaryClipDescription?.label==label) {
                    if (Build.VERSION.SDK_INT>=28) cm.clearPrimaryClip()
                    else cm.setPrimaryClip(ClipData.newPlainText("",""))
                }
            }
        },45000)
        notifyUser(if(sensitive) "已复制，请立即粘贴并清理剪贴板" else "已复制")
    }
    private fun display(issued: LocalAdmin.Issued, stickers: Boolean, publicAccess:Boolean) {
        issued.use {
            if (!allowed()) return
            val bytes=it.take()
            try {
                val token=String(bytes,Charsets.US_ASCII)
                val stickerInfo=if(stickers) "已授权" else "未授权"
                val kind=if(publicAccess) "公网" else "本机"
                val box=AlertDialog.Builder(activity).setTitle("$kind Bearer · 仅本次可复制")
                    .setMessage("凭据 ${issued.id().take(8)} · 本地表情$stickerInfo\nAuthorization 请求头值已遮盖\n\nBearer ••••••••\n\n请用下方按钮复制完整值。复制后可能留在系统剪贴板。")
                    .setPositiveButton("关闭",null)
                    .setNeutralButton("复制 Bearer 值") { _,_ -> if (allowed()) copy("Bearer $token",true) }
                    .create()
                checkNotNull(box.window).addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                box.setOnDismissListener { box.setMessage(""); secret=null }
                secret=box
                box.show()
            } finally { bytes.fill(0) }
        }
    }
    private val scopeNames=linkedMapOf(Right.PROFILE to "资料与目录", Right.SUBMIT to "投递",
        Right.QUERY_OWN to "查询自己的任务", Right.PREVIEW to "读取校样和缩略图")
    private fun issue(a:LocalAdmin.Account, publicAccess:Boolean=false) {
        val agent=a.agent()
        val accountAllowsStickers=Right.LOCAL_STICKERS in a.grant().rights()
        val labels=arrayOf("长期有效，直到手动撤销","30 天","90 天","1 年")
        val panel=android.widget.LinearLayout(activity).apply {
            orientation=android.widget.LinearLayout.VERTICAL
            val pad=(16*resources.displayMetrics.density).toInt()
            setPadding(pad,0,pad,0)
        }
        val options=android.widget.RadioGroup(activity)
        labels.forEachIndexed { index,label ->
            options.addView(android.widget.RadioButton(activity).apply {
                id=android.view.View.generateViewId()
                text=label
                isChecked=index==0
            })
        }
        panel.addView(options)
        val scopes=if(publicAccess) scopeNames.mapValues { (right,label) ->
            android.widget.CheckBox(activity).apply {
                isEnabled=right in a.grant().rights()
                text=if(isEnabled) label else "$label · 账户未授权"
                isChecked=isEnabled && right==Right.PROFILE
                panel.addView(this)
            }
        } else emptyMap()
        val allow=android.widget.CheckBox(activity).apply {
            text="允许使用本地表情"
            isChecked=false
            isEnabled=accountAllowsStickers
        }
        panel.addView(allow)
        panel.addView(android.widget.TextView(activity).apply {
            text=if(accountAllowsStickers) "账户已允许表情。勾选仅对本次新凭据生效。"
                else "账户尚未允许表情，请先在账户管理中开启。"
        })
        if(publicAccess) panel.addView(android.widget.TextView(activity).apply {
            text="公网投递始终需要手机确认。只授予需要的权限，签发不会开启公网入口。"
        })
        dialog().setTitle(if(publicAccess) "公网凭据 · "+a.displayName() else "本机凭据 · 期限与权限")
            .setView(android.widget.ScrollView(activity).apply { addView(panel) })
            .setPositiveButton("创建") { _,_ ->
                if(!allowed()) return@setPositiveButton
                val now=java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)
                val stickers=accountAllowsStickers && allow.isChecked
                val choice=options.indexOfChild(options.findViewById(options.checkedRadioButtonId))
                val end=when(choice) {
                    1 -> now.plusDays(30).toInstant()
                    2 -> now.plusDays(90).toInstant()
                    3 -> now.plusYears(1).toInstant()
                    else -> null
                }
                val selectedRights=scopes.filterValues { it.isChecked }.keys.toMutableSet()
                if(publicAccess) {
                    if(selectedRights.isEmpty()) return@setPositiveButton notifyUser("请至少勾选一项基础权限")
                    if(stickers) selectedRights.add(Right.LOCAL_STICKERS)
                }
                work { office ->
                    val issued=if(publicAccess) office.admin.issuePublic(agent,selectedRights,end)
                        else office.admin.issueLocal(agent,stickers,end)
                    ui.post {
                        if (allowed()) display(issued,stickers,publicAccess) else {
                            issued.close()
                            work { it.admin.revoke(agent,issued.id()) }
                        }
                    }
                }
            }.show()
    }
    private fun manage(a: LocalAdmin.Account, credentials: List<LocalAdmin.Credential>) {
        val agent=a.agent()
        fun stamp(i:Instant)=i.atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        fun status(c: LocalAdmin.Credential)=when {
            c.revokedAt()!=null -> "已撤销"
            c.expiresAt()?.isAfter(Instant.now())==false -> "已过期"
            !a.enabled() -> "账户停用"
            else -> "有效"
        }
        val stickers=Right.LOCAL_STICKERS in a.grant().rights()
        val actions=listOf("创建本机凭据",if(a.enabled()) "停用账户" else "启用账户","删除账户",
            if(stickers) "关闭账户本地表情权限" else "开启账户本地表情权限","创建公网 Bearer 凭据")
        val options=actions+
            credentials.sortedByDescending { it.createdAt() }.map { c ->
                val stickerScope=if(Right.LOCAL_STICKERS in c.scope()) "已授权" else "未授权"
                val kind=if(c.publicBearer()) "公网" else "本机"
                val rights=scopeNames.filterKeys { it in c.scope() }.values.joinToString("、")
                "$kind · "+c.id().take(8)+" · "+status(c)+"\n"+rights+"\n凭据表情"+stickerScope+"\n创建 "+stamp(c.createdAt())+
                    "\n"+(c.expiresAt()?.let { "到期 "+stamp(it) } ?: "长期有效")+
                    "\n最近使用 "+(c.lastUsed()?.let(::stamp) ?: "从未")+
                    if(c.revokedAt()==null) " · 点此撤销" else ""
            }
        val grantLabel=if(stickers) "已开启" else "已关闭"
        dialog().setTitle("账户表情$grantLabel · "+a.displayName()+"\n"+agent.id()).setItems(options.toTypedArray()) { _,index ->
            if(!allowed()) return@setItems
            when(index) {
                0 -> if (!a.enabled()) notifyUser("请先启用账户") else issue(a)
                4 -> if (!a.enabled()) notifyUser("请先启用账户") else issue(a,true)
                1 -> confirm(options[1]+" "+a.displayName()+"？") {
                    work { if(a.enabled()) it.direct.off(agent.id(),"DISABLED");it.admin.setEnabled(agent,!a.enabled()); ui.post { refresh() } }
                }
                2 -> confirm("删除 "+a.displayName()+" 的账户、凭据和授权？历史仍保留，不可撤销。") {
                    work { it.deleteAccount(agent); ui.post { refresh() } }
                }
                3 -> confirm(if(stickers) "撤销 ${a.displayName()} 的本地表情权限？本机及公网凭据将无法使用表情，已有 OAuth 会话也会失效。"
                    else "允许 ${a.displayName()} 使用已开放的本地表情？OAuth 随账户生效。本机及公网凭据仍需单独授权，旧凭据权限不变。") {
                    work {
                        if(stickers) it.direct.off(agent.id(),"SCOPE_CHANGE")
                        it.admin.setLocalStickers(agent,!stickers)
                        ui.post { notifyUser(if(stickers) "已撤销表情权限" else "已允许使用表情") }
                    }
                }
                else -> {
                    val c=credentials.sortedByDescending { it.createdAt() }[index-actions.size]
                    if(c.revokedAt()==null) confirm("撤销 "+c.id().take(8)+"？立即失效。") {
                        work { it.admin.revoke(agent,c.id()); ui.post { notifyUser("已撤销") } }
                    }
                }
            }
        }.show()
    }
    private fun accounts(plate: String?): Unit = work { office ->
        val admin=office.admin
        val owner=plate?.let { office.plateOwner(it) }
        val list=admin.accounts().filter { plate==null || it.enabled() && (owner==null || owner==it.agent().id()) }
        val options=list.map { it.displayName()+" · "+it.agent().id() }+
            if(plate==null) "＋ 创建助手账户" else "取消这张图片的所有助手授权"
        ui.post {
            if (!allowed()) return@post
            dialog().setTitle(if(plate==null) "选择助手管理凭据" else "仅授权一位助手读取本张图片")
                .setItems(options.toTypedArray()) { _,i ->
                    val a=list.getOrNull(i)
                    if (plate!=null) confirm(options[i]+"？将替换原授权，复制任务编号供查询。") {
                        work {
                            it.sharePlate(activity,plate,a?.agent()?.id())
                            ui.post { if (allowed()) copy(plate.substringBefore('_')) }
                        }
                    } else if (a==null) input("助手名称") { name ->
                        require(name.isNotEmpty())
                        work {
                            val agent=Agent("mbx_"+UUID.randomUUID().toString().take(12))
                            admin.create(agent,name,Grant(defaultGrant,20,Budget().hard()))
                            ui.post { refresh(); if (allowed()) accounts(null) }
                        }
                    } else work {
                        val creds=admin.credentials(a.agent())
                        ui.post { if (allowed()) manage(a,creds) }
                    }
                }.show()
        }
    }
    private fun directAccounts()=work { office ->
        val accounts=office.admin.accounts().filter { it.enabled() && Right.SUBMIT in it.grant().rights() }
        val labels=accounts.map { it.displayName()+" · "+it.agent().id()+"\n"+office.direct.description(it.agent().id()) }
        ui.post {
            if(!allowed()) return@post
            dialog().setTitle("受控直达 · 按账户授权")
                .setItems((labels+"查看本机审计").toTypedArray()) { _,i ->
                    if(!allowed()) return@setItems
                    val a=accounts.getOrNull(i)
                    if(a==null) dialog().setTitle("最近直达记录 · UTC")
                        .setMessage(office.direct.audit().joinToString("\n").ifBlank {"暂无记录"}).show()
                    else directOptions(a,office)
                }.show()
        }
    }
    private fun directOptions(a:LocalAdmin.Account,office:PostOffice) {
        val agent=a.agent().id()
        val modes=listOf("本次远程服务会话","15 分钟","1 小时","长期，直到手动关闭")
        dialog().setTitle(a.displayName()+" · 直达期限")
            .setItems((listOf("关闭此账户直达")+modes).toTypedArray()) { _,i ->
                if(!allowed()) return@setItems
                if(i==0) {
                    office.direct.off(agent)
                    refresh()
                    return@setItems
                }
                val fields=android.widget.LinearLayout(activity).apply {
                    orientation=android.widget.LinearLayout.VERTICAL
                    setPadding(48,10,48,10)
                }
                fun number(title:String,default:Int):EditText {
                    fields.addView(android.widget.TextView(activity).apply { text=title })
                    return EditText(activity).apply {
                        inputType=InputType.TYPE_CLASS_NUMBER
                        setText(default.toString())
                        fields.addView(this)
                    }
                }
                val mm=number("单封实体长度上限 · 1–350 mm",100)
                val count=number("每日最多封数 · 1–50",3)
                val images=number("单封图片上限 · 0–3",1)
                val from=number("安静开始 · 0–23 时",22)
                val to=number("安静结束 · 0–23 时，相同则不静音",8)
                val stickers=android.widget.CheckBox(activity).apply {
                    text="允许已授权的本地表情"
                    isEnabled=Right.LOCAL_STICKERS in a.grant().rights()
                }
                fields.addView(stickers)
                dialog().setTitle(a.displayName()+" · "+modes[i-1])
                    .setView(android.widget.ScrollView(activity).apply {addView(fields)})
                    .setPositiveButton("核对") { _,_ ->
                        if(!allowed()) return@setPositiveButton
                        val l=runCatching { DirectStore.Limits(mm.text.toString().toInt(),count.text.toString().toInt(),
                            images.text.toString().toInt(),from.text.toString().toInt(),to.text.toString().toInt(),stickers.isChecked) }
                            .getOrNull() ?: return@setPositiveButton notifyUser("参数超出范围，未更改")
                        confirm("允许 ${a.displayName()}（$agent）在线时自动出纸？\n${modes[i-1]} · 单封 ${l.mm} mm · 每日 ${l.perDay} 封 · 最多 ${l.images} 图 · 表情${if(l.stickers) "允许" else "禁止"} · 静音 ${l.quietFrom}–${l.quietTo} 时。离线来信不会补打。") {
                            if(i==1 && office.oauth==null) notifyUser("请先启动远程会话")
                            else {
                                runCatching { office.direct.set(agent,listOf(0,15,60,-1)[i-1],l) }
                                    .onFailure { notifyUser("保存失败，直达已停用") }
                                refresh()
                            }
                        }
                    }.show()
            }.show()
    }
    private fun oauthDialog() = work { office ->
        val gateway=office.oauth
        if(gateway==null) {
            ui.post { notifyUser("请先启动远程入口") }
            return@work
        }
        val requests=gateway.requests()
        val sessions=gateway.grants()
        val agents=office.admin.accounts().filter { it.enabled() }
        val options=requests.map { "待确认 · "+it.match()+"\n"+it.issuer()+"\n"+it.scope() }+
            sessions.map { "撤销会话 "+it.id().take(8)+" · "+it.agent()+"\n"+it.scope() }
        ui.post {
            if(!allowed()) return@post
            if(options.isEmpty()) { notifyUser("暂无授权请求或会话");return@post }
            dialog().setTitle("ChatGPT · 授权与会话").setItems(options.toTypedArray()) { _,i ->
                if(!allowed()) return@setItems
                if(i>=requests.size) {
                    val id=sessions[i-requests.size].id()
                    confirm("立即撤销本次授权及其刷新令牌？") {
                        work { gateway.revoke(id);ui.post { notifyUser("已撤销") } }
                    }
                } else {
                    val r=requests[i]
                    val names=agents.map { it.displayName()+" · "+it.agent().id() }+"拒绝请求"
                    dialog().setTitle("请对照浏览器编号 "+r.match()+"，选择授权账户")
                        .setItems(names.toTypedArray()) { _,n ->
                            val a=agents.getOrNull(n)
                            val label=if(a==null) "拒绝 "+r.match()+"？" else
                                "仅批准你亲自发起的 ChatGPT 连接。编号 "+r.match()+"，授权 "+a.displayName()+"\n"+
                                r.issuer()+"\n"+r.scope()+"\n持续有效直至撤销。不会自动打印。"
                            confirm(label) {
                                work { gateway.decide(r.match(),a?.agent());ui.post { notifyUser("请回浏览器继续") } }
                            }
                        }.show()
                }
            }.show()
        }
    }
    private val vault=TunnelVault(activity)
    private val cloudPrefs=activity.getSharedPreferences("cloud",0)
    private val remote=CloudProvider(activity)
    private val selected get()=cloudPrefs.getString("mode","quick")!!
    private fun select(mode:String) {
        if(CloudService.running) return
        cloudPrefs.edit().putString("mode",mode).apply()
        refresh()
    }
    private fun setupNamed() {
        if(CloudService.running) return
        input("固定公网域名 · 只填主机名",vault.hostname) { raw ->
            val host=raw.lowercase(java.util.Locale.ROOT)
            require(TunnelVault.valid(host))
            val token=EditText(activity).apply {
                inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD or
                    android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine=true
                isSaveEnabled=false
                isLongClickable=false
                setTextIsSelectable(false)
                importantForAutofill=android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                imeOptions=android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                filters=arrayOf(android.text.InputFilter.LengthFilter(8192))
                hint="Tunnel Token"
            }
            val box=dialog().setTitle("Named · 启用 OAuth").setView(token)
                .setMessage("仅输入该隧道的运行凭据。新配置将覆盖旧配置。域名 $host 必须指向 http://127.0.0.1:18766。保存不会启动隧道。")
                .setPositiveButton("加密保存") { _,_ ->
                    if(!allowed() || CloudService.running) return@setPositiveButton
                    val value=ByteArray(token.length()) { token.text[it].code.toByte() }
                    token.text.clear()
                    Connections.io.execute {
                        try {
                            vault.save(host,value)
                            ui.post { select("named"); if(allowed()) notifyUser("已加密保存，请手动启动") }
                        } catch(_:Exception) {
                            ui.post { if(allowed()) notifyUser("保存失败，请检查凭据或系统密钥") }
                        } finally { value.fill(0) }
                    }
                }.create()
            checkNotNull(box.window).addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            box.setOnDismissListener { token.text.clear();secret=null }
            secret=box
            box.show()
        }
    }
    private fun providers() {
        if(CloudService.running) return
        val options=mutableListOf("Quick · 临时测试，最多 15 分钟")
        if(vault.configured) options.add("Named · "+vault.hostname)
        options.add("配置 Named 与 OAuth")
        if(vault.configured) options.add("清除 Named 凭据")
        dialog().setTitle("Cloudflare Tunnel").setItems(options.toTypedArray()) { _,i ->
            if(!allowed() || CloudService.running) return@setItems
            when {
                i==0 -> select("quick")
                options[i].startsWith("Named") -> select("named")
                options[i].startsWith("配置") -> setupNamed()
                else -> confirm("从本机删除 Named 凭据？同时撤销该域名的 OAuth 授权。") {
                    work { office ->
                        if(!CloudService.running) {
                            office.forgetHost(vault.hostname)
                            vault.clear()
                            ui.post { select("quick") }
                        }
                    }
                }
            }
        }.show()
    }
    private fun openRemote(reconnect:Boolean) {
        val mode=selected
        val named=mode=="named"
        if(named && !vault.configured) { setupNamed();return }
        if(service.port(activity)==18766) { notifyUser("请将本机端口改为 8766 或其他空闲端口");return }
        if(Build.VERSION.SDK_INT>=33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),62)
            return
        }
        val target=if(named) "Named · https://"+vault.hostname+"/mcp" else "Quick · 临时公网 URL，最多 15 分钟，每次重连地址可能变化"
        val action=if(reconnect) "重新连接" else "启动"
        confirm("$action $target？将经 Cloudflare 提供 OAuth 访问。公网 Bearer 默认关闭。服务条款适用。不会转发本机 8766。") {
            if(mode==selected) {
                if(reconnect && CloudService.running) CloudService.request(activity,CloudService.RECONNECT)
                else if(!CloudService.running) remote.start()
            }
        }
    }
    fun action(req: JSONObject) {
        if(!allowed()) return
        val port=service.port(activity)
        when(req.getString("action")) {
            "directAdmin" -> directAccounts()
            "directStop" -> {
                val state=PostOffice.directState ?: return
                runCatching { state.stop() }.onSuccess { notifyUser("全部直达已关。已经开始发送的纸条无法收回。") }
                    .onFailure { notifyUser("停止记录写入失败，请立即关闭隧道") }
                refresh()
            }
            "refreshLocal" -> refresh()
            "cloudStart" -> openRemote(false)
            "cloudStop" -> confirm("停止公网入口？本机收件和蓝牙继续工作。") { remote.stop() }
            "cloudRetry" -> openRemote(true)
            "cloudCopy" -> if(remote.status()==ExposureState.online) remote.publicBaseUrl?.let { copy("$it/mcp") }
            "bearerCopy" -> PostOffice.currentGateway?.publicBearerUrl()?.takeIf { it.isNotEmpty() }?.let { copy(it) }
            "bearerOn","bearerOff" -> {
                val gateway=PostOffice.currentGateway ?: return
                val enable=req.getString("action")=="bearerOn"
                if(gateway.publicBearerUrl().isEmpty() || gateway.publicBearerEnabled()==enable) return
                fun change() {
                    runCatching {
                        check(PostOffice.currentGateway===gateway && (!enable || remote.status()==ExposureState.online))
                        gateway.setPublicBearer(enable)
                    }.onSuccess { notifyUser(if(enable) "公网 Bearer 已开启" else "公网 Bearer 已关闭") }
                        .onFailure { notifyUser("入口已变化，请核对连接状态") }
                    refresh()
                }
                if(!enable) change()
                else confirm("开启本次 Named 公网 Bearer？所有未过期、未撤销的公网凭据将可访问下方入口。出纸仍需手机确认。停止或重建隧道后自动关闭。\n"+gateway.publicBearerUrl()) { change() }
            }
            "oauthAdmin" -> oauthDialog()
            "localStart" -> confirm("只在 127.0.0.1:$port 开启收件？同机客户端需要凭据。") {
                if (Build.VERSION.SDK_INT>=33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
                    activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),61)
                else service.control(activity,true)
            }
            "localStop" -> confirm("停止本机收件？队列和收藏将保留。") { service.control(activity,false) }
            "localPort" -> input("停止后可改端口 · 1024–65535",port.toString(),true) {
                require(it.toInt() in 1024..65535 && it.toInt()!=18766 && service.current !in listOf(LocalState.starting,LocalState.listening,LocalState.stopping))
                prefs.edit().putInt("port",it.toInt()).apply()
                refresh()
            }
            "localAccounts" -> accounts(null)
            "localGrant" -> accounts(req.getString("id"))
            "localProvider" -> providers()
            "localCopy" -> copy("Streamable HTTP\nhttp://127.0.0.1:$port/mcp\nAuthorization: Bearer <TOKEN>")
        }
    }
}
