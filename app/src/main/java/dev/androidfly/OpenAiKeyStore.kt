package dev.androidfly

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import dev.androidfly.engine.realtime.OpenAiApiKey
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores a personal API key in authenticated ciphertext under a non-exportable
 * Android Keystore key. No API key is written to preferences or a backup.
 *
 * All AndroidFly components run in one process. The lock also covers different
 * instances so a read, replacement or deletion cannot observe a partial change.
 */
internal class OpenAiKeyStore(context: Context, namespace: String = "default") {
    private val directory = context.noBackupFilesDir
    private val file: File
    private val pending: File
    private val aliasPrefix: String

    init {
        require(NAMESPACE.matches(namespace))
        file = File(directory, "androidfly-openai-key-$namespace.bin")
        pending = File(directory, "androidfly-openai-key-$namespace.bin.pending")
        aliasPrefix = "dev.androidfly.openai.key.$namespace."
    }

    /** This checks for a stored record without accessing or decrypting the key. */
    fun hasKey(): Boolean = synchronized(lock) { file.isFile }

    /** A damaged record, missing key or unavailable Keystore produces no credential. */
    fun read(): OpenAiApiKey? = synchronized(lock) {
        try {
            val bytes = ByteArray(MAX_RECORD_BYTES + 1)
            var size = 0
            file.inputStream().use { input ->
                while (size < bytes.size) {
                    val count = input.read(bytes, size, bytes.size - size)
                    if (count < 0) break
                    size += count
                }
            }
            if (size !in (HEADER_BYTES + TAG_BYTES)..MAX_RECORD_BYTES ||
                MAGIC.indices.any { bytes[it] != MAGIC[it] }
            ) return@synchronized null
            val generation = String(bytes, MAGIC.size, GENERATION_BYTES, Charsets.US_ASCII)
            if (!GENERATION.matches(generation)) return@synchronized null
            val wrappingKey = keyStore().getKey(aliasPrefix + generation, null) as? SecretKey
                ?: return@synchronized null
            val iv = bytes.copyOfRange(IV_OFFSET, HEADER_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(bytes, 0, HEADER_BYTES)
            val plaintext = cipher.doFinal(bytes, HEADER_BYTES, size - HEADER_BYTES)
            try {
                OpenAiApiKey.parse(String(plaintext, Charsets.UTF_8))
            } finally {
                plaintext.fill(0)
            }
        } catch (_: Exception) {
            // Do not expose an exception or a damaged secret in diagnostics.
            null
        }
    }

    /**
     * Each replacement gets a new wrapping key. The old record and wrapping key
     * remain usable until the fully written replacement is atomically renamed.
     * A missing or invalidated old wrapping key cannot prevent replacement.
     */
    fun save(key: OpenAiApiKey): Boolean = synchronized(lock) {
        var store: KeyStore? = null
        var newAlias: String? = null
        var committed = false
        try {
            val loaded = keyStore()
            store = loaded
            val generation = UUID.randomUUID().toString().replace("-", "")
            val alias = aliasPrefix + generation
            if (loaded.containsAlias(alias)) return@synchronized false
            newAlias = alias
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            generator.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            val wrappingKey = generator.generateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
            val iv = cipher.iv
            if (iv.size != IV_BYTES) return@synchronized false
            val header = MAGIC + generation.toByteArray(Charsets.US_ASCII) + iv
            cipher.updateAAD(header)
            val plaintext = key.bytes()
            val ciphertext = try {
                cipher.doFinal(plaintext)
            } finally {
                plaintext.fill(0)
            }
            FileOutputStream(pending).use { output ->
                Os.chmod(pending.absolutePath, OWNER_READ_WRITE)
                output.write(header)
                output.write(ciphertext)
                output.fd.sync()
            }
            // Both files are in the same private directory, so rename is atomic.
            Os.rename(pending.absolutePath, file.absolutePath)
            committed = true
            purgeAliases(loaded, keep = alias)
            true
        } catch (_: Exception) {
            false
        } finally {
            if (!committed) {
                pending.delete()
                val alias = newAlias
                if (alias != null) {
                    try {
                        store?.deleteEntry(alias)
                    } catch (_: Exception) {
                        // A later replacement or deletion also removes orphaned keys.
                    }
                }
            }
        }
    }

    /** Remove the encrypted record and every wrapping key owned by this store. */
    fun delete(): Boolean = synchronized(lock) {
        val recordRemoved = !file.exists() || file.delete()
        val pendingRemoved = !pending.exists() || pending.delete()
        val keysRemoved = try {
            purgeAliases(keyStore(), keep = null)
        } catch (_: Exception) {
            false
        }
        recordRemoved && pendingRemoved && keysRemoved
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun purgeAliases(store: KeyStore, keep: String?): Boolean = try {
        val aliases = store.aliases()
        val owned = mutableListOf<String>()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (alias.startsWith(aliasPrefix) &&
                GENERATION.matches(alias.substring(aliasPrefix.length)) && alias != keep
            ) owned += alias
        }
        owned.forEach(store::deleteEntry)
        true
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GENERATION_BYTES = 32
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val TAG_BITS = TAG_BYTES * 8
        const val MAX_KEY_BYTES = 512
        const val OWNER_READ_WRITE = 0x180 // 0600
        val MAGIC = byteArrayOf(0x41, 0x46, 0x4b, 0x01)
        val IV_OFFSET = MAGIC.size + GENERATION_BYTES
        val HEADER_BYTES = IV_OFFSET + IV_BYTES
        val MAX_RECORD_BYTES = HEADER_BYTES + MAX_KEY_BYTES + TAG_BYTES
        val NAMESPACE = Regex("[A-Za-z0-9_-]{1,64}")
        val GENERATION = Regex("[0-9a-f]{32}")
        val lock = Any()
    }
}
