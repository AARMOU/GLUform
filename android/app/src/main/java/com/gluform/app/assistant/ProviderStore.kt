package com.gluform.app.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Optional and private to this app installation. Run on Dispatchers.IO. */
internal class ProviderStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "assistant-provider.v1"))
    private val alias = "gluform.provider.v1"
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(create: Boolean): SecretKey {
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }

    @Synchronized fun read(): Provider? {
        if (!file.baseFile.exists()) return null
        val bytes = file.readFully()
        require(bytes.size in 29..32768)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        val decoded = cipher.doFinal(bytes, 12, bytes.size - 12)
        val json = JSONObject(String(decoded, Charsets.UTF_8))
        return Provider(Protocol.valueOf(json.getString("protocol")), json.getString("endpoint"),
            json.getString("model"), json.getString("key"), json.optInt("outputLimit", Provider.DEFAULT_OUTPUT))
    }

    @Synchronized fun save(config: Provider?) {
        if (config == null) {
            file.delete()
            check(!file.baseFile.exists())
            val ks = store
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
            return
        }
        val json = JSONObject().put("protocol", config.format.name).put("endpoint", config.endpoint)
            .put("model", config.model).put("key", config.secret).put("outputLimit",config.outputLimit)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val iv = cipher.iv
        require(iv.size == 12)
        val encrypted = cipher.doFinal(json.toString().toByteArray())
        val stream = file.startWrite()
        try {
            stream.write(iv)
            stream.write(encrypted)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
}
