package org.agentmailbox.app

import android.app.Activity
import android.os.Bundle
import android.widget.*
import org.agentmailbox.app.c2.C2TestNoteRenderer
import org.json.JSONObject
import java.util.Base64

/** Native fallback and diagnostics use the same live socket, archive and dispatch gate. */
class MainActivity : Activity() {
    private lateinit var detail: TextView
    private lateinit var connect: Button
    private lateinit var test: Button
    private val render: () -> Unit = {
        val state = Connections.state
        detail.text = "Paperang C2 · "+state.name+"\n"+Connections.reason
        connect.text = if (state == Link.ready) "断开连接" else "连接与探测"
        connect.isEnabled = state !in listOf(Link.connecting,Link.probing,Link.disconnecting)
        test.isEnabled = state == Link.ready
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        detail = TextView(this).apply { textSize = 18f }
        connect = Button(this).apply { setOnClickListener {
            if (Connections.state == Link.ready) Connections.disconnect() else Connections.connect(this@MainActivity)
        } }
        test = Button(this).apply {
            text = "打印诊断纸条"
            setOnClickListener {
                isEnabled=false
                Connections.io.execute {
                    val prepared=runCatching {
                        val r=C2TestNoteRenderer.render(DevicePlate.EDITOR)
                        val request = JSONObject("""{"layout":{"font_id":"system","template_id":"note","body_present":true,"layout_version":"diagnostic","border_id":"none","border_version":"none","stickers":[]},"blocks":[{"type":"paragraph","text":"这是一张测试纸条。"}]}""")
                        request.put("action","print").put("height",r.heightRows)
                            .put("packed",Base64.getEncoder().encodeToString(r.bytes))
                        val plate=checkNotNull(PostOffice.get(applicationContext).proof(request))
                        request to PrintProof(plate)
                    }.getOrNull()
                    runOnUiThread {
                        if(!isFinishing && !isDestroyed) {
                            if(prepared==null) {
                                render()
                                Toast.makeText(this@MainActivity,"无法生成校样，请检查连接",Toast.LENGTH_LONG).show()
                            } else prepared.second.dialog(this@MainActivity,"保存成品并打印一张测试纸？")
                                .setNegativeButton("取消") { _,_ -> render() }.setOnCancelListener { render() }
                                .setPositiveButton("确认打印") { _,_ -> printTest(prepared.first) }.show()
                        }
                    }
                }
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40,144,40,40)
            addView(detail)
            addView(Button(context).apply { text = "刷新设备"; setOnClickListener { Connections.refresh() } })
            addView(connect)
            addView(test)
            addView(Button(context).apply { text = "返回"; setOnClickListener { finish() } })
        })
    }
    private fun printTest(request:JSONObject) {
        Connections.io.execute {
            val result=runCatching { PostOffice.get(applicationContext).print(request) }
            runOnUiThread {
                render()
                Toast.makeText(this, if(result.isSuccess) "请在收藏册核对结果" else "请检查存储与连接，先核对历史再重试",Toast.LENGTH_LONG).show()
            }
        }
    }
    override fun onResume() { super.onResume(); Connections.attach(this,render) }
    override fun onPause() { Connections.detach(render); super.onPause() }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        Connections.refresh(results.firstOrNull()!=0)
    }
}
