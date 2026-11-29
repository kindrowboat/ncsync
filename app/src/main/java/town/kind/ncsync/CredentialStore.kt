package town.kind.ncsync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import town.kind.ncsync.engine.Account
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the one signed-in account: the server and login name in plain JSON,
 * the app password encrypted with AES-GCM under a key made in the Android
 * Keystore. The key never leaves the Keystore, and the file is left out of
 * backups (see the manifest), so if the key is gone or the file can't be
 * read, [load] returns null and the user signs in again.
 */
class CredentialStore(context: Context) {
    private val file = File(context.noBackupFilesDir, "account.json")

    fun save(server: String, loginName: String, appPassword: String) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val sealed = cipher.doFinal(appPassword.toByteArray(Charsets.UTF_8))
        val json = JSONObject()
            .put("server", server).put("loginName", loginName)
            .put("iv", b64(cipher.iv)).put("appPassword", b64(sealed))
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(file)) { tmp.delete(); error("couldn't write ${file.name}") }
    }

    fun load(): Account? = runCatching {
        if (!file.exists()) return null
        val j = JSONObject(file.readText())
        val key = key(create = false) ?: return null
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, unb64(j.getString("iv"))))
        val pass = String(cipher.doFinal(unb64(j.getString("appPassword"))), Charsets.UTF_8)
        Account(j.getString("server"), j.getString("loginName"), pass)
    }.getOrNull()

    /** Forgets the account here. The app password still exists on the server until revoked there. */
    fun clear() {
        file.delete()
        keystore().deleteEntry(ALIAS)
    }

    private fun key(create: Boolean): SecretKey? {
        (keystore().getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        if (!create) return null
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return gen.generateKey()
    }

    private fun keystore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "ncsync-app-password"
        const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
