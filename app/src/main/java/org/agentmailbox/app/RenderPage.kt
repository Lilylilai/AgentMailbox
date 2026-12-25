package org.agentmailbox.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.*
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** One request, one read-only document. Shares the editor origin and committed IndexedDB
 * resources. No Activity, JS interface, network, file access, or admin message channel. */
internal class RenderPage(private val context:Context) {
    private val main=Handler(Looper.getMainLooper())
    private val html="""<!doctype html><html data-mailbox-render><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'">
        <script type="module" src="raster.js"></script></head><body></body></html>"""
    fun call(request:JSONObject):JSONObject {
        check(Looper.myLooper()!=Looper.getMainLooper())
        val result=CompletableFuture<String>()
        var web:WebView?=null
        var port:WebMessagePort?=null
        val input=request.toString()
        main.post {
            if(result.isDone) return@post
            runCatching {
                val page=WebView(context)
                web=page
                page.settings.apply {
                    javaScriptEnabled=true
                    domStorageEnabled=true
                    allowFileAccess=false
                    allowContentAccess=false
                    blockNetworkLoads=true
                    mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    cacheMode=WebSettings.LOAD_NO_CACHE
                }
                page.webViewClient=object:WebViewClient() {
                    override fun shouldOverrideUrlLoading(view:WebView,req:WebResourceRequest)=true
                    override fun shouldInterceptRequest(view:WebView,req:WebResourceRequest):WebResourceResponse {
                        val file=ShellPolicy.asset(req.url.toString(),req.isForMainFrame,req.method)
                        if(file=="index.html") return WebResourceResponse("text/html","UTF-8",html.byteInputStream())
                        if(file==null) return WebResourceResponse("text/plain","UTF-8",403,"Forbidden",emptyMap(),"".byteInputStream())
                        val mime=when(file.substringAfterLast('.')) {
                            "png"->"image/png"
                            "json"->"application/json"
                            else->"text/javascript"
                        }
                        return WebResourceResponse(mime,"UTF-8",context.assets.open(file))
                    }
                    override fun onPageFinished(view:WebView,url:String) {
                        if(url!=ShellPolicy.HOME || result.isDone || port!=null) return
                        val pipe=view.createWebMessageChannel()
                        port=pipe[0]
                        pipe[0].setWebMessageCallback(object:WebMessagePort.WebMessageCallback(){
                            override fun onMessage(sender:WebMessagePort,msg:WebMessage) {
                                if(sender===port && view.url==ShellPolicy.HOME)
                                    result.complete(msg.data?.takeIf { it.length<=3200000 } ?: "")
                            }
                        })
                        view.postWebMessage(WebMessage(input,arrayOf(pipe[1])),Uri.parse(ShellPolicy.ORIGIN))
                    }
                    override fun onRenderProcessGone(view:WebView,detail:RenderProcessGoneDetail):Boolean {
                        result.completeExceptionally(IOException())
                        return true
                    }
                }
                page.loadUrl(ShellPolicy.HOME)
            }.onFailure { result.completeExceptionally(IOException()) }
        }
        val data=try { JSONObject(result.get(12,TimeUnit.SECONDS)) }
        catch (_:Exception) { throw IOException("RENDER_UNAVAILABLE") }
        finally {
            result.cancel(false)
            main.post { runCatching { port?.close() }; web?.destroy() }
        }
        if(data.optString("error")=="ASSET_MISSING") throw IllegalArgumentException("ASSET_MISSING")
        if(data.has("error")) throw IOException("RENDER_UNAVAILABLE")
        return data
    }
}
