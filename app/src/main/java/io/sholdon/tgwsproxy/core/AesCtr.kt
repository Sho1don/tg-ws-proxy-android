package io.sholdon.tgwsproxy.core

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class AesCtr(key: ByteArray, iv: ByteArray) {
    private val cipher: Cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    }

    fun update(data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        return cipher.update(data) ?: ByteArray(0)
    }

    fun advance(bytes: Int) {
        update(ByteArray(bytes))
    }
}
