package org.agentmailbox.app

import android.content.Context
import android.security.keystore.*
import java.security.KeyStore
import java.util.Base64
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

/** Dedicated tunnel credential. Neither tunnel secrets nor OAuth tokens go to WebView. */
internal class TunnelVault(c:Context) {
    private val store=c.getSharedPreferences("edge-private",Context.MODE_PRIVATE)
    private val alias="Mailbox.Named.v1"
    val hostname get()=store.getString("hostname","")!!
    val configured get()=hostname.isNotEmpty() && store.contains("cipher") && store.getBoolean("enableOAuth",false)
    private fun key(create:Boolean):SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias,null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun save(host:String,token:ByteArray) {
        try {
            require(valid(host) && token.size in 32..8192 && token.all { it.toInt() in 33..126 })
            val aes=Cipher.getInstance("AES/GCM/NoPadding")
            aes.init(Cipher.ENCRYPT_MODE,key(true))
            aes.updateAAD(host.toByteArray())
            check(aes.iv.size==12)
            val bytes=aes.iv+aes.doFinal(token)
            check(store.edit().putString("hostname",host).putBoolean("enableOAuth",true)
                .putString("cipher",Base64.getEncoder().encodeToString(bytes)).commit())
        } finally { token.fill(0) }
    }
    fun open(host:String):ByteArray {
        check(configured && host==hostname && valid(host))
        val b=Base64.getDecoder().decode(store.getString("cipher",null))
        val aes=Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,b,0,12))
        aes.updateAAD(host.toByteArray())
        return aes.doFinal(b,12,b.size-12)
    }
    fun clear() { check(store.edit().clear().commit()) }
    companion object {
        fun valid(h:String)= h.length<=253 && h.matches(Regex("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?[.])+[a-z]{2,63}")) &&
            !listOf(".localhost",".internal",".local",".trycloudflare.com",".test",".invalid").any { h.endsWith(it) }
    }
}
