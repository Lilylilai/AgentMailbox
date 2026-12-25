package org.agentmailbox.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import org.agentmailbox.app.c2.*
import org.agentmailbox.app.core.Raster
import java.util.concurrent.Executors

internal enum class Link {
    permission_required, bluetooth_off, unpaired, disconnected, connecting, probing, ready, disconnecting, error
}
internal class ConnectionState {
    @Volatile var state = Link.disconnected
        private set
    fun refresh(allowed: Boolean, enabled: Boolean, paired: Boolean, live: Boolean): Link {
        state = when {
            !allowed -> Link.permission_required
            !enabled -> Link.bluetooth_off
            !paired -> Link.unpaired
            live && state == Link.ready -> Link.ready
            else -> Link.disconnected
        }
        return state
    }
    fun connecting() { state = Link.connecting }
    fun probing() { check(state == Link.connecting || state == Link.ready); state = Link.probing }
    fun probed() { check(state == Link.probing); state = Link.ready }
    fun failed() { state = Link.error }
    fun stopping() { state = Link.disconnecting }
}

/** Exactly one serial owner of transport, probe, journal and dispatch for both Activities. */
@SuppressLint("MissingPermission")
internal object Connections {
    val io = Executors.newSingleThreadExecutor()
    // Only immutable job snapshots and derived caches. No transport or journal writes.
    val albumReads = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    private val machine = ConnectionState()
    val state get() = machine.state
    @Volatile var reason = ""
        private set
    @Volatile var info: C2PrinterInfo? = null
        private set
    @Volatile private var printer: C2Printer? = null
    @Volatile private var device: BluetoothDevice? = null
    private lateinit var context: Context
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val permitted get() = Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    private fun devices() = adapter?.bondedDevices.orEmpty().filter {
        val n = it.name.orEmpty()
        n.contains("Paperang", true) || n.contains("C2", true)
    }
    private val receiver = object: BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val lost = intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED
            @Suppress("DEPRECATION")
            val peer = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            if (lost && peer != null && peer == device) {
                printer?.aclLost=true
                disconnect("设备已离开或断开")
            }
            else if (!lost) refresh()
        }
    }
    fun attach(a: Activity, listener: () -> Unit) {
        if (!::context.isInitialized) {
            context = a.applicationContext
            val f = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, f)
        }
        listeners.add(listener)
        refresh()
    }
    fun detach(listener: () -> Unit) { listeners.remove(listener) }
    private fun publish(detail: String) {
        reason = detail
        ui.post { listeners.toList().forEach { it() } }
    }
    private fun close() {
        runCatching { printer?.close() }
        printer = null
        info = null
        device = null
    }
    fun refresh(denied: Boolean = false) {
        io.execute {
            runCatching {
                val allowed = permitted
                val enabled = allowed && adapter?.isEnabled == true
                val list = if (enabled) devices() else emptyList()
                val live = printer != null && device in list
                if (!live) close()
                when (machine.refresh(allowed, enabled, list.isNotEmpty(), live)) {
                    Link.ready -> probe()
                    Link.unpaired -> publish("未找到已配对的 C2，请检查设备并在系统设置配对。")
                    Link.bluetooth_off -> publish("请先打开系统蓝牙。")
                    Link.permission_required -> publish(if (denied) "权限被拒绝，请在设置中允许附近设备。" else "连接需要附近设备权限。")
                    else -> publish("请先断开官方喵喵机 App 的连接。")
                }
            }.onFailure { fail("设备已消失或探测超时，请检查电源和配对。") }
        }
    }
    fun connect(a: Activity) {
        if (!permitted) {
            if (Build.VERSION.SDK_INT >= 31) a.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 41)
            return
        }
        val list = runCatching { devices() }.getOrDefault(emptyList())
        if (list.isEmpty() || adapter?.isEnabled != true) return refresh()
        if (list.size == 1) open(list.single())
        else AlertDialog.Builder(a).setTitle("选择已配对的 C2")
            .setItems(list.map { it.name + " · " + it.address.takeLast(5) }.toTypedArray()) { _, i -> open(list[i]) }.show()
    }
    private fun open(d: BluetoothDevice) = io.execute {
        if (printer != null) return@execute
        machine.connecting()
        publish("正在连接已配对设备")
        try {
            device = d
            printer = C2Printer(BluetoothSocketTransport.connect(d))
            probe()
        } catch (_: SecurityException) {
            close()
            machine.refresh(false,false,false,false)
            publish("请授予蓝牙连接权限。")
        } catch (_: Exception) {
            fail(if (printer == null) "无法连接，可能被官方喵喵机占用或设备已关机。" else "探测失败，请检查 C2 和纸宽。")
        }
    }
    private fun probe() {
        machine.probing()
        publish("核对固件与打印宽度")
        val details = checkNotNull(printer).probeAndReadInfo()
        DevicePlate.checked(details)
        check(context.getSharedPreferences("c2-device",Context.MODE_PRIVATE).edit()
            .putString("last",DevicePlate.record(details).toString()).commit())
        info = details
        machine.probed()
        publish("内容 ${DevicePlate.scale(details)}× · 左右各 ${DevicePlate.margin(details)} 点 · ${details.paperWidthMm} mm · ${details.printWidthDots} 点 · ${details.dpi} dpi · 固件 ${details.firmware} · 偏移 ${details.offsetStart} · 包长 ${details.maxPacketLength}")
    }
    fun disconnect(detail: String = "连接已关闭") = io.execute {
        machine.stopping()
        publish("正在关闭蓝牙连接")
        close()
        machine.refresh(true,true,true,false)
        publish(detail)
    }
    private fun fail(message: String) {
        close()
        machine.failed()
        publish(message)
    }
    fun send(r: Raster,trace:SendTrace) {
        val details = checkNotNull(info)
        check(state == Link.ready && r.width()==details.printWidthDots && r.dpi()==details.dpi &&
            r.profile().revision()==DevicePlate.profile(details).revision())
        try { checkNotNull(printer).printRaster(r.packed(), r.rows(), details,trace) }
        catch (e: Exception) {
            fail("发送中断，结果待确认。请先核对纸张。")
            throw e
        }
    }
}
