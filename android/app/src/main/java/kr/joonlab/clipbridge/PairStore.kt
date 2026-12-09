package kr.joonlab.clipbridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 페어링 결과(맥 주소·포트·기기 토큰)를 저장한다.
 * 토큰은 Android Keystore 의 AES-256-GCM 키로 암호화해 SharedPreferences 에 둔다.
 * 키는 기기 밖으로 나가지 않으므로, 백업·복원으로 옮겨진 값은 풀리지 않는다(그때는 다시 페어링).
 */
class PairStore(ctx: Context) {
    data class Paired(val host: String, val port: Int, val token: String, val at: Long)

    private val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): Paired? {
        val host = prefs.getString(K_HOST, null) ?: return null
        val iv = prefs.getString(K_IV, null) ?: return null
        val ct = prefs.getString(K_CT, null) ?: return null
        return try {
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            val token = String(c.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
            Paired(host, prefs.getInt(K_PORT, PairUri.DEFAULT_PORT), token, prefs.getLong(K_AT, 0L))
        } catch (e: Exception) {
            // 키가 없어졌거나(앱 데이터 복원 등) 값이 깨졌다 → 페어링 안 된 것으로 본다
            clear()
            null
        }
    }

    fun save(host: String, port: Int, token: String): Paired {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(token.toByteArray(Charsets.UTF_8))
        val at = System.currentTimeMillis()
        prefs.edit()
            .putString(K_HOST, host).putInt(K_PORT, port).putLong(K_AT, at)
            .putString(K_IV, Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .putString(K_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
            .commit()
        return Paired(host, port, token, at)
    }

    fun clear() {
        prefs.edit().clear().commit()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return gen.generateKey()
    }

    private companion object {
        const val PREFS = "pair"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "clipbridge-pair-token"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val K_HOST = "host"
        const val K_PORT = "port"
        const val K_AT = "pairedAt"
        const val K_IV = "tokenIv"
        const val K_CT = "tokenCt"
    }
}
