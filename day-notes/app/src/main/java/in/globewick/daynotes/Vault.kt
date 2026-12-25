package `in`.globewick.daynotes

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypts everything the app stores (AES-256-GCM). The data key is itself stored encrypted, by a key that lives
 * in the phone's Android Keystore and cannot be copied off the phone.
 */
object Vault {
    private const val ALIAS = "daynotes"
    private lateinit var key: SecretKeySpec
    private val random = SecureRandom()

    fun init(c: Context) {
        val f = File(c.filesDir, "key.bin")
        if (f.exists()) {
            // Never replace an existing key: that would make every saved note unreadable
            var last: Exception? = null
            for (i in 0 until 5) try { key = SecretKeySpec(decrypt(master(false), f.readBytes(), "key"), "AES"); return } catch (e: Exception) { last = e; Thread.sleep(200) }
            throw IllegalStateException("The encryption key could not be opened", last)
        }
        val raw = ByteArray(32).also { random.nextBytes(it) }
        val m = master(true)
        val sealed = m.let { k -> Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, k); updateAAD("key".toByteArray()); iv + doFinal(raw) } }
        check(decrypt(m, sealed, "key").contentEquals(raw))
        save(f, sealed)
        key = SecretKeySpec(raw, "AES")
    }

    private fun master(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "keystore key missing" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    private fun decrypt(k: SecretKey, b: ByteArray, label: String): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, b, 0, 12)); updateAAD(label.toByteArray()); doFinal(b, 12, b.size - 12)
    }

    /** The label ties data to its place, so an encrypted piece cannot be passed off as another. */
    fun seal(b: ByteArray, label: String): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        return Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)); updateAAD(label.toByteArray()); iv + doFinal(b) }
    }
    fun open(b: ByteArray, label: String): ByteArray = decrypt(key, b, label)

    /** Writes to a temporary name first, so a crash never leaves half a file. */
    fun save(f: File, b: ByteArray) {
        val tmp = File(f.path + ".tmp")
        tmp.outputStream().use { it.write(b); it.fd.sync() }
        if (!tmp.renameTo(f)) throw java.io.IOException("could not save ${f.name}")
    }
}
