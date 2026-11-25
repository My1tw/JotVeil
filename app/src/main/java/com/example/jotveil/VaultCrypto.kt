package com.example.jotveil

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class VaultCrypto(private val key: SecretKey) {
    fun seal(data: ByteArray, purpose: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == NONCE_BYTES)
        cipher.updateAAD(purpose.toByteArray())
        return cipher.iv + cipher.doFinal(data)
    }

    fun open(data: ByteArray, purpose: String): ByteArray {
        require(data.size >= NONCE_BYTES + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, NONCE_BYTES))
        cipher.updateAAD(purpose.toByteArray())
        return cipher.doFinal(data, NONCE_BYTES, data.size - NONCE_BYTES)
    }

    companion object {
        private const val NONCE_BYTES = 12

        fun device(existingVault: Boolean, alias: String): VaultCrypto {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = store.getKey(alias, null) as SecretKey? ?: run {
                check(!existingVault) { "找不到现有笔记的设备密钥" }
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                    init(
                        KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                        )
                            .setKeySize(256)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .build()
                    )
                }.generateKey()
            }
            return VaultCrypto(key)
        }
    }
}
