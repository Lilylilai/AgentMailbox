package org.agentmailbox.app

import java.net.URI

/** Binding is a listener decision. Provider selection never changes the listening address. */
internal enum class Binding { loopback, lan, tailscale_ip }
internal enum class ExposureState { not_configured, unavailable, starting, online, degraded, auth_error, stopped, error }
internal enum class LocalState { stopped, starting, listening, stopping, port_conflict, permission_error, crashed, error }
internal data class Capabilities(
    val requiresExternalAgent: Boolean, val supportsPrivateAccess: Boolean, val supportsPublicAccess: Boolean
)
internal interface ExposureProvider {
    val providerId: String
    val displayName: String
    val capabilities: Capabilities
    val publicBaseUrl: String?
    val diagnostics: String
    fun configure(base: String?)
    fun start(): ExposureState
    fun stop(): ExposureState
    fun status(): ExposureState
}

internal object Providers {
    // The foreground service owns the socket. This adapter only attaches the local route.
    class Local(private val state: () -> LocalState) : ExposureProvider {
        override val providerId = "local_only"
        override val displayName = "仅限本机"
        override val capabilities = Capabilities(false,true,false)
        override val publicBaseUrl: String? = null
        override val diagnostics = "仅同机可用 · 无远程入口"
        @Volatile private var attached = false
        override fun configure(base: String?) = require(base == null)
        override fun start(): ExposureState { attached=true; return status() }
        override fun stop(): ExposureState { attached=false; return status() }
        override fun status() = if (!attached) ExposureState.stopped else when (state()) {
            LocalState.listening -> ExposureState.online
            LocalState.starting -> ExposureState.starting
            LocalState.stopped, LocalState.stopping -> ExposureState.stopped
            else -> ExposureState.error
        }
    }
    private class Candidate(
        override val providerId: String, override val displayName: String,
        override val capabilities: Capabilities, override val diagnostics: String
    ) : ExposureProvider {
        override var publicBaseUrl: String? = null
            private set
        override fun configure(base: String?) {
            if (base != null) {
                require(providerId=="custom_reverse_proxy" && base.length<=253)
                val url=URI(base)
                require(url.scheme=="https" && url.host!=null && url.rawUserInfo==null &&
                    url.rawQuery==null && url.rawFragment==null && url.rawPath in listOf("","/") &&
                    (url.port==-1 || url.port in 1..65535))
            }
            publicBaseUrl=base
        }
        override fun status()=ExposureState.unavailable
        override fun start()=status()
        override fun stop()=status()
    }
    val local=Local { MailboxRemoteService.current }
    val all: List<ExposureProvider> = listOf(
        local,
        Candidate("custom_reverse_proxy","自建反向代理",Capabilities(true,false,true),"需要外部代理 · 仅校验 HTTPS 地址格式"),
        Candidate("cloudflare_tunnel","Cloudflare Tunnel",Capabilities(true,true,true),"需要外部代理，尚未接入"),
        Candidate("tailscale","Tailscale",Capabilities(true,true,true),"兼容性待验证 · 私人 tailnet 与公开 Funnel 分开配置"),
        Candidate("ngrok","ngrok",Capabilities(true,false,true),"尚未实现 · 需外部代理或适配 SDK"),
        Candidate("openai_secure_mcp_tunnel","OpenAI Secure MCP Tunnel",Capabilities(true,true,false),"需要外部客户端 · Android 待验证")
    )
    data class CloudflareConfig(val kind: Mode = Mode.named, val hostname: String? = null) {
        enum class Mode { named, quick_test_only }
    }
    enum class TailscaleMode { private_tailnet, public_funnel }
}

/** Native admin controls the only non-local runtime. Descriptors never grant network access. */
internal class CloudProvider(private val activity:android.app.Activity):ExposureProvider {
    override val providerId="cloudflare_tunnel"
    override val displayName="Cloudflare Tunnel"
    override val capabilities=Capabilities(false,false,true)
    override val diagnostics get()=CloudService.report.state.name
    override val publicBaseUrl get()=CloudService.report.url.takeIf { status()==ExposureState.online }?.removeSuffix("/mcp")
    override fun configure(base:String?) { require(base==null) } // Credentials go through TunnelVault only.
    override fun start():ExposureState {
        val named=activity.getSharedPreferences("cloud",0).getString("mode","quick")=="named"
        CloudService.request(activity,if(named) CloudService.NAMED else CloudService.QUICK)
        return status()
    }
    override fun stop():ExposureState { CloudService.request(activity,CloudService.STOP);return status() }
    override fun status()=when(CloudService.report.state) {
        Edge.not_configured -> ExposureState.not_configured
        Edge.starting,Edge.registered -> ExposureState.starting
        Edge.online -> ExposureState.online
        Edge.auth_error -> ExposureState.auth_error
        Edge.network_down,Edge.degraded -> ExposureState.degraded
        Edge.stopping,Edge.stopped -> ExposureState.stopped
        else -> ExposureState.error
    }
}
