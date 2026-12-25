package org.agentmailbox.app

import org.json.JSONObject
import java.util.UUID
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.*
import android.widget.FrameLayout
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Executors

class MailboxActivity : Activity() {
    private val controls by lazy { LocalControls(this,::deliver) }
    private var port: WebMessagePort? = null
    private var custom = false
    private var saving: ByteArray? = null
    private var confirming = false
    @Volatile private var newestHistory = ""
    private val connectionListener: () -> Unit = { status() }

    private fun deliver(body: JSONObject) {
        runOnUiThread {
            if (page?.url == ShellPolicy.HOME) port?.postMessage(WebMessage(body.toString()))
        }
    }
    private fun problem(message: String) {
        deliver(JSONObject().put("type","error").put("reason",message))
        runOnUiThread { if(page != null) toast(message) }
    }
    private fun work(block: (PostOffice) -> Unit) {
        Connections.io.execute {
            try { block(PostOffice.get(applicationContext)) }
            catch(e: Exception) {
                runOnUiThread { confirming=false }
                problem(when(e.message) {
                    "OVER_BUDGET" -> "超过本模板的纸长、字数或图片预算，请缩短后再打印。"
                    "REPLAY" -> "这份任务已存在，请查看收藏册。"
                    "PROFILE_CHANGED" -> "设备参数变化，请重新生成并确认快照。"
                    "OFFLINE" -> "请先连接打印机。"
                    "ACTIVE_JOB" -> "任务仍在队列，暂不能删除。"
                    "SPACE" -> "存储空间不足，请先腾出空间。"
                    else -> "操作失败，请检查本机空间、任务状态与连接，先核对历史再重试。"
                })
            }
        }
    }
    private fun status() {
        val state = Connections.state
        val detail = Connections.reason
        fun event(count: Int) = JSONObject().put("type","status").put("bluetooth",state.name)
            .put("reason",detail).put("pending",count)
        if(page?.url != ShellPolicy.HOME) return
        deliver(event(lastPending))
        work { office ->
            office.sync()
            lastPending = office.pending()
            if(state==Connections.state) deliver(event(lastPending))
        }
    }
    @Volatile private var lastPending = 0
    private fun bridge(web: WebView) {
        if (page !== web || web.url != ShellPolicy.HOME || port!=null) return
        val channel = web.createWebMessageChannel()
        port = channel[0]
        channel[0].setWebMessageCallback(object: WebMessagePort.WebMessageCallback() {
            override fun onMessage(sender: WebMessagePort, message: WebMessage) {
                if (sender !== port || web.url!=ShellPolicy.HOME || page!==web) return
                try {
                    val body = requireNotNull(message.data)
                    require(body.length<=3200000)
                    command(JSONObject(body))
                } catch (_: Exception) { problem("本机请求无效。") }
            }
        })
        web.postWebMessage(WebMessage("mailbox-v2",arrayOf(channel[1])),Uri.parse(ShellPolicy.ORIGIN))
    }

    private fun command(req: JSONObject) {
        when(val action=req.getString("action")) {
            "status" -> { status(); controls.refresh() }
            "directAdmin","directStop","cloudStart","cloudStop","cloudRetry","cloudCopy","bearerOn","bearerOff","bearerCopy","oauthAdmin","localStart","localStop","localPort","localAccounts","localProvider","localCopy","localGrant","refreshLocal" ->
                controls.action(req)
            "review" -> work { deliver(it.review(req)) }
            "connect" -> Connections.connect(this)
            "disconnect" -> Connections.disconnect()
            "archiveEdit" -> work { deliver(it.editArchive(req)) }
            "history" -> {
                val token=req.getString("generation")
                val skip=req.getInt("offset")
                require(token.length<=64 && skip>=0)
                newestHistory=token
                val channel=port
                Connections.albumReads.execute {
                    if(newestHistory!=token) return@execute
                    val result=try { PostOffice.get(applicationContext).history(skip) }
                        catch (_:Exception) { JSONObject().put("type","history").put("error",true) }
                    runOnUiThread {
                        if(port===channel && newestHistory==token)
                            deliver(result.put("generation",token).put("offset",skip))
                    }
                }
            }
            "view" -> work { deliver(it.view(req)) }
            "physicalView" -> work { office ->
                val proof=PrintProof(office.physicalView(req))
                runOnUiThread {
                    if(page?.url==ShellPolicy.HOME && !isFinishing && !isDestroyed)
                        proof.dialog(this,"按归档设备参数查看，不会发送。").setPositiveButton("关闭",null).show()
                }
            }
            "png","jpg","share" -> work {
                val (name,bytes)=it.export(req,action=="jpg")
                if(action=="share") share(bytes) else runOnUiThread { save(name,bytes) }
            }
            "regenerate","delete","paper","print","reprint","resume","approveIncoming","rejectIncoming" -> {
                if(confirming) return problem("请先完成本次确认。")
                confirming=true
                work { office ->
                    val proof=office.proof(req)
                    val title = try {
                        when(action) {
                            "approveIncoming" -> "确认当前校样并留档？助手可读取已授权的原图。出纸仍需在收藏册手动发送。"
                            "rejectIncoming" -> "取消这份投递？"
                            "delete" -> office.references(req)
                            "paper" -> "我已看到纸条 · 仅记录人工回执，不改变设备状态"
                            "reprint" -> "从旧成品另建任务，可能再次出纸。确认重新打印？"
                            "regenerate" -> "按当前设备重新确认并留档？本次不发送。"
                            "resume" -> "确认发送原先等待中的纸条？"
                            else -> if(Connections.state==Link.ready) "先保存电子成品，再发送给 C2？"
                                else "打印机未连接。保存电子成品并等待手动发送？"
                        }
                    } catch(e: Exception) { runOnUiThread { confirming=false }; throw e }
                    val preview=proof?.let(::PrintProof)
                    runOnUiThread { confirm(title,req,preview) }
                }
            }
            else -> problem("不支持此操作。")
        }
    }
    private fun confirm(title: String,req: JSONObject,preview:PrintProof?) {
        if(page?.url != ShellPolicy.HOME || isFinishing || isDestroyed) {
            confirming=false
            return
        }
        val dialog=preview?.dialog(this,title) ?: AlertDialog.Builder(this).setMessage(title)
        val note=if(req.getString("action")=="paper") android.widget.EditText(this).apply {
            hint="可选备注 · 仅保存在本机"
            setSingleLine()
            filters=arrayOf(android.text.InputFilter.LengthFilter(120))
            dialog.setView(this)
        } else null
        dialog
            .setNegativeButton("取消") { _,_ -> confirming=false }.setOnCancelListener { confirming=false }
            .setPositiveButton("确认") { _,_ ->
                if(note!=null) req.put("note",note.text.toString().trim())
                work { office ->
                    try {
                        when(req.getString("action")) {
                            "approveIncoming" -> office.confirmIncoming(req)
                            "rejectIncoming" -> office.reject(req)
                            "delete" -> office.delete(req)
                            "paper" -> office.paper(req)
                            else -> office.print(req)
                        }
                        deliver(JSONObject().put("type","updated"))
                    } finally { runOnUiThread { confirming=false; status(); controls.refreshInbox() } }
                }
            }.show()
    }
    @Suppress("DEPRECATION")
    private fun save(name: String,bytes: ByteArray) {
        if (saving!=null || page?.url!=ShellPolicy.HOME) return problem("暂时无法打开保存位置。")
        saving=bytes
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type=if(name.endsWith(".jpg")) "image/jpeg" else "image/png"
                putExtra(Intent.EXTRA_TITLE,name)
            },42)
        } catch (_: Exception) { saving=null; problem("无法打开文件保存器。") }
    }
    private fun share(bytes: ByteArray) {
        val folder=File(cacheDir,"outbox").apply { mkdirs() }
        folder.listFiles()?.filter { System.currentTimeMillis()-it.lastModified()>86400000 }?.forEach { it.delete() }
        val copy=File(folder,UUID.randomUUID().toString()+".png")
        copy.writeBytes(bytes)
        val uri=Uri.parse("content://$packageName.images/"+copy.name)
        val intent=Intent(Intent.ACTION_SEND).apply {
            type="image/png"
            putExtra(Intent.EXTRA_STREAM,uri)
            clipData=android.content.ClipData.newUri(contentResolver,"Mailbox",uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runOnUiThread {
            if(page?.url==ShellPolicy.HOME) runCatching { startActivity(Intent.createChooser(intent,"分享电子成品")) }
                .onFailure { problem("无法打开系统分享。") }
        }
    }
    override fun onRequestPermissionsResult(code: Int,permissions: Array<out String>,results: IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if(code==62) {
            toast(if(results.firstOrNull()==0) "已允许通知，请再次点启动并确认" else "请允许通知后重试")
            return
        }
        if(code==61) {
            if(results.firstOrNull()==0 && !isFinishing && !isDestroyed)
                MailboxRemoteService.control(this,true)
            else MailboxRemoteService.denied()
            return
        }
        Connections.refresh(results.firstOrNull()!=0)
    }

    private var page: WebView? = null
    private lateinit var picker: Picker
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        picker = Picker(state?.getInt("next", 100) ?: 100)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.rgb(255, 250, 243))
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        val version = WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull()
        if (version == null || version < 100) {
            AlertDialog.Builder(this).setTitle("请更新 Android System WebView")
                .setMessage("编辑器需要 WebView 100 或更高版本。更新后请重新打开。")
                .setPositiveButton("关闭") { _, _ -> finish() }
                .setNeutralButton("硬件诊断") { _, _ -> diagnostics(); finish() }
                .setOnCancelListener { finish() }.show()
            return
        }
        WebView.setWebContentsDebuggingEnabled(false)
        val web = WebView(this)
        page = web
        web.isSaveEnabled = false
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            setAllowFileAccessFromFileURLs(false)
            @Suppress("DEPRECATION")
            setAllowUniversalAccessFromFileURLs(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            blockNetworkLoads = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true)
            cacheMode = WebSettings.LOAD_NO_CACHE
            if (Build.VERSION.SDK_INT >= 33) isAlgorithmicDarkeningAllowed = false
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean,
                                        result: android.os.Message): Boolean {
                blocked()
                return false
            }
        }
        web.setDownloadListener { _, _, _, _, _ -> blocked() }
        web.webViewClient = LocalClient()
        root.addView(web)
        web.loadUrl(ShellPolicy.HOME)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::editorBack
            )
        }
        if (state?.getBoolean("picking") == true) toast("选图已中断，请重新选择。")
    }

    // Only for legacy dispatch. API 33+ gestures go through the platform dispatcher above.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy back dispatch through API 32")
    override fun onBackPressed() = editorBack()

    private fun editorBack() {
        val web = page
        if (web == null || web.url != ShellPolicy.HOME) {
            moveTaskToBack(true)
            return
        }
        // Static local command only. No native object or user data exposed to script.
        web.evaluateJavascript("window.closeEditorPanel?.()") { handled ->
            if (page === web && !isFinishing && handled != "true") moveTaskToBack(true)
        }
    }

    private var pickingFont=false
    private fun chooseFont() {
        if(pickingFont) return
        val intent=Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type="*/*"
            putExtra(Intent.EXTRA_MIME_TYPES,FontImport.types)
            putExtra(Intent.EXTRA_LOCAL_ONLY,true)
        }
        runCatching { pickingFont=true; startActivityForResult(intent,43) }
            .onFailure { pickingFont=false; toast("无法打开本机文件选择器") }
    }

    private fun diagnostics() = startActivity(Intent(this, MainActivity::class.java))
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    private fun blocked() = toast("已拦截链接，邮箱只打开本机页面。")

    private inner class LocalClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            when (ShellPolicy.action(view.url, req.url.toString(), req.isForMainFrame,
                    req.hasGesture() && !req.isRedirect, req.method)) {
                ShellPolicy.Action.DIAGNOSTICS -> diagnostics()
                ShellPolicy.Action.FONT -> chooseFont()
                ShellPolicy.Action.PICK -> choose(false)
                ShellPolicy.Action.CUSTOM -> choose(true)
                ShellPolicy.Action.BLOCK -> blocked()
            }
            return true
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (url==ShellPolicy.HOME) bridge(view)
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            port?.close()
            port=null
            if (url != ShellPolicy.HOME) {
                view.stopLoading()
                blocked()
                view.loadUrl(ShellPolicy.HOME)
            }
        }

        override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse {
            val name = ShellPolicy.asset(req.url.toString(), req.isForMainFrame, req.method)
            val input = name?.let { runCatching { assets.open(it) }.getOrNull() }
            if (input == null) {
                if (req.isForMainFrame) view.post { if (view === page) blocked() }
                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                    emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }
            val mime = when (name.substringAfterLast('.')) {
                "html" -> "text/html"
                "png" -> "image/png"
                "json" -> "application/json"
                "css" -> "text/css"
                else -> "text/javascript"
            }
            return WebResourceResponse(mime, "UTF-8", 200, "OK",
                mapOf("X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store"), input)
        }
    }

    @Suppress("DEPRECATION")
    private fun choose(asCustom: Boolean) {
        val code = picker.begin() ?: return toast("请等本次选图完成。")
        custom=asCustom
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_MIME_TYPES, Originals.types)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
        try {
            startActivityForResult(intent, code)
        } catch (_: RuntimeException) {
            picker.result(code, false)
            toast("系统文件选择器不可用。")
        }
    }

    @Deprecated("Framework Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (requestCode==43) {
            if (!pickingFont) return
            pickingFont=false
            if(resultCode!=RESULT_OK) return
            if(uri?.scheme!="content" || data.clipData!=null) return toast("请选择单个本机字体文件")
            worker.execute {
                runCatching { FontImport.read(contentResolver,uri) }.onSuccess {
                    deliver(JSONObject().put("type","font").put("data",android.util.Base64.encodeToString(it,android.util.Base64.NO_WRAP)))
                }.onFailure { runOnUiThread { toast("导入失败，请选择可读取的 TTF 或 OTF，最大 8 MiB。") } }
            }
            return
        }
        if (requestCode==42) {
            val bytes=saving
            saving=null
            if (resultCode!=RESULT_OK) return
            if (uri==null || uri.scheme!="content" || bytes==null) return problem("导出已中断，请重新保存。")
            worker.execute {
                runCatching { requireNotNull(contentResolver.openOutputStream(uri,"wt")).use { it.write(bytes) } }
                    .onSuccess { runOnUiThread { toast("电子版已保存。") } }
                    .onFailure { problem("导出失败，本机收藏不受影响。") }
            }
            return
        }
        val single = resultCode == RESULT_OK && uri?.scheme == "content" && data.clipData == null
        if (!picker.result(requestCode, single)) {
            if (resultCode == RESULT_OK) toast("无法导入，请重新选择一张本机图片。")
            return
        }
        val host = page ?: return
        worker.execute {
            val result = runCatching {
                ImageImport.load(contentResolver, checkNotNull(uri), File(filesDir, "editor-originals"))
            }
            runOnUiThread {
                picker.finish()
                if (page !== host || host.url != ShellPolicy.HOME) return@runOnUiThread
                result.onSuccess {
                    // One way only. No grant, source URI, path or native object crosses the boundary.
                    host.postWebMessage(WebMessage(JSONObject(it).put("custom",custom).toString()), Uri.parse(ShellPolicy.ORIGIN))
                }.onFailure {
                    toast("导入失败。请选择静态 PNG、JPEG、WebP，≤8 MiB、1600 万像素、单边 8192，并检查存储空间。")
                }
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putInt("next", picker.next)
        out.putBoolean("picking", picker.busy || pickingFont)
        super.onSaveInstanceState(out)
    }

    override fun onPause() {
        controls.pause()
        Connections.detach(connectionListener)
        page?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        page?.onResume()
        Connections.attach(this,connectionListener)
        controls.resume()
        controls.refresh()
    }

    override fun onDestroy() {
        port?.close()
        port=null
        picker.dispose()
        worker.shutdownNow()
        page?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        page = null
        super.onDestroy()
    }
}
