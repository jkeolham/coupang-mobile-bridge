package com.hoeunworks.coupangbridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * v2.17 — 대한항공 자동 재로그인 자격증명 보관.
 *
 * 사용자가 앱 화면에서 직접 입력한 아이디·비밀번호만 받습니다(큐·파라미터로 받지 않음).
 * 값은 AndroidKeyStore 의 AES-256-GCM 키로 암호화해 앱 전용 SharedPreferences 에
 * 암호문·IV 만 남깁니다. 평문은 로그·응답·상태 어디에도 싣지 않으며,
 * 상태 조회는 [hasCredentials] 여부만 돌려줍니다.
 */
object KalCredentialStore {

    private const val TAG = "KalCredentialStore"
    private const val FILE = "kal_credentials"
    private const val KEY_ALIAS = "kal_auto_login_v217"
    private const val KEY_ID_CT = "id_ct"
    private const val KEY_ID_IV = "id_iv"
    private const val KEY_PW_CT = "pw_ct"
    private const val KEY_PW_IV = "pw_iv"
    private const val KEY_AUTO = "auto_relogin"

    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): Pair<String, String> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(ct, Base64.NO_WRAP) to
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
    }

    private fun decrypt(ctB64: String?, ivB64: String?): String? {
        if (ctB64.isNullOrBlank() || ivB64.isNullOrBlank()) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.w(TAG, "자격증명 복호화 실패: " + t.javaClass.simpleName)
            null
        }
    }

    /** 앱 화면에서 입력한 자격증명을 암호화해 저장하고 자동 재로그인을 켭니다. */
    fun save(ctx: Context, id: String, password: String): Boolean {
        if (id.isBlank() || password.isEmpty()) return false
        return try {
            val (idCt, idIv) = encrypt(id.trim())
            val (pwCt, pwIv) = encrypt(password)
            sp(ctx).edit()
                .putString(KEY_ID_CT, idCt).putString(KEY_ID_IV, idIv)
                .putString(KEY_PW_CT, pwCt).putString(KEY_PW_IV, pwIv)
                .putBoolean(KEY_AUTO, true)
                .apply()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "자격증명 저장 실패: " + t.javaClass.simpleName)
            false
        }
    }

    fun clear(ctx: Context) {
        sp(ctx).edit().clear().apply()
    }

    fun hasCredentials(ctx: Context): Boolean =
        !sp(ctx).getString(KEY_ID_CT, null).isNullOrBlank() &&
            !sp(ctx).getString(KEY_PW_CT, null).isNullOrBlank()

    fun autoReloginEnabled(ctx: Context): Boolean =
        sp(ctx).getBoolean(KEY_AUTO, false) && hasCredentials(ctx)

    /** 자동 재로그인 실행 직전에만 호출합니다. 반환값은 로그·응답에 싣지 마세요. */
    fun load(ctx: Context): Pair<String, String>? {
        val p = sp(ctx)
        val id = decrypt(p.getString(KEY_ID_CT, null), p.getString(KEY_ID_IV, null)) ?: return null
        val pw = decrypt(p.getString(KEY_PW_CT, null), p.getString(KEY_PW_IV, null)) ?: return null
        if (id.isBlank() || pw.isEmpty()) return null
        return id to pw
    }
}
