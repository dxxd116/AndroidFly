package dev.androidfly

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.engine.realtime.OpenAiApiKey
import java.io.File
import java.security.KeyStore
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Uses isolated aliases and fake credentials against the device's real Android Keystore. */
@RunWith(AndroidJUnit4::class)
class OpenAiKeyStoreTest {
    private lateinit var context: Context
    private lateinit var namespace: String
    private lateinit var store: OpenAiKeyStore

    private val first = "sk-androidfly_first_fixture_0123456789abcdef"
    private val second = "sk-androidfly_second_fixture_0123456789abcdef"
    private val third = "sk-androidfly_third_fixture_0123456789abcdef"

    @Before fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        namespace = "test_" + UUID.randomUUID().toString().replace("-", "")
        store = OpenAiKeyStore(context, namespace)
    }

    @After fun cleanUp() {
        assertTrue(store.delete())
        assertTrue(OpenAiKeyStore(context, namespace + "_other").delete())
    }

    @Test fun ciphertextSurvivesNewInstanceAndUsesNonExportableAes256() {
        assertFalse(store.hasKey())
        assertNull(store.read())
        assertTrue(store.save(key(first)))
        assertTrue(store.hasKey())

        val record = record()
        assertTrue(record.isFile)
        assertEquals(context.noBackupFilesDir.canonicalFile, record.parentFile?.canonicalFile)
        assertEquals(0x180, Os.stat(record.absolutePath).st_mode and 0x1ff)
        val firstRecord = record.readBytes()
        assertFalse(String(firstRecord, Charsets.ISO_8859_1).contains(first))
        assertKey(first, OpenAiKeyStore(context, namespace).read())

        val alias = aliases().single()
        val wrappingKey = androidKeys().getKey(alias, null) as SecretKey
        assertNull(wrappingKey.encoded)
        val info = SecretKeyFactory.getInstance(wrappingKey.algorithm, "AndroidKeyStore")
            .getKeySpec(wrappingKey, KeyInfo::class.java) as KeyInfo
        assertEquals(256, info.keySize)
        assertTrue(info.blockModes.contains(KeyProperties.BLOCK_MODE_GCM))

        assertTrue(store.save(key(first)))
        assertKey(first, store.read())
        assertFalse(firstRecord.contentEquals(record.readBytes()))
        assertFalse(aliases().contains(alias))
        assertEquals(1, aliases().size)
        assertTrue(store.save(key(second)))
        assertKey(second, OpenAiKeyStore(context, namespace).read())
        assertEquals(1, aliases().size)
    }

    @Test fun tamperingOrMissingKeystoreKeyFailsClosedAndCanBeReplaced() {
        assertTrue(store.save(key(first)))
        val changed = record().readBytes()
        val changedHeader = changed.copyOf()
        changedHeader[0] = (changedHeader[0].toInt() xor 1).toByte()
        record().writeBytes(changedHeader)
        assertNull(store.read())
        changed[changed.lastIndex] = (changed.last().toInt() xor 1).toByte()
        record().writeBytes(changed)
        assertTrue(store.hasKey())
        assertNull(store.read())
        record().writeBytes(ByteArray(1024 * 1024) { 0x41 })
        assertNull(store.read())

        assertTrue(store.save(key(second)))
        assertKey(second, store.read())
        androidKeys().deleteEntry(aliases().single())
        assertTrue(store.hasKey())
        assertNull(store.read())
        assertTrue(store.save(key(third)))
        assertKey(third, store.read())
        assertEquals(1, aliases().size)
    }

    @Test fun failedReplacementKeepsThePriorRecordAndKey() {
        assertTrue(store.save(key(first)))
        val oldRecord = record().readBytes()
        val oldAlias = aliases().single()
        assertTrue(pending().mkdir())

        assertFalse(store.save(key(second)))
        assertArrayEquals(oldRecord, record().readBytes())
        assertKey(first, OpenAiKeyStore(context, namespace).read())
        assertEquals(listOf(oldAlias), aliases())
    }

    @Test fun deleteRemovesRecordAndAllOwnedWrappingKeysAndIsIdempotent() {
        assertTrue(store.save(key(first)))
        val orphan = aliasPrefix() + "00000000000000000000000000000000"
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(orphan, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generator.generateKey()
        assertEquals(2, aliases().size)
        assertTrue(store.delete())
        assertFalse(record().exists())
        assertFalse(store.hasKey())
        assertNull(store.read())
        assertTrue(aliases().isEmpty())
        assertTrue(store.delete())
    }

    @Test fun oneNamespaceCannotRemoveAnotherNamespacesKey() {
        val other = OpenAiKeyStore(context, namespace + "_other")
        assertTrue(store.save(key(first)))
        assertTrue(other.save(key(second)))
        assertTrue(store.save(key(third)))
        assertKey(second, other.read())
        assertTrue(store.delete())
        assertKey(second, other.read())
        assertTrue(other.delete())
    }

    @Test fun concurrentInstancesNeverReadAPartialReplacement() {
        assertTrue(store.save(key(first)))
        val allowed = listOf(first, second, third).map { it.toByteArray(Charsets.UTF_8) }
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(3)
        try {
            val writers = listOf(second, third).map { text ->
                executor.submit(Callable {
                    start.await()
                    OpenAiKeyStore(context, namespace).save(key(text))
                })
            }
            val reader = executor.submit(Callable {
                start.await()
                repeat(8) {
                    val current = OpenAiKeyStore(context, namespace).read() ?: return@Callable false
                    val bytes = current.bytes()
                    if (allowed.none { it.contentEquals(bytes) }) return@Callable false
                }
                true
            })
            start.countDown()
            (writers + reader).forEach { assertTrue(it.get(30, TimeUnit.SECONDS)) }
            val current = store.read()
            assertNotNull(current)
            assertTrue(allowed.any { it.contentEquals(requireNotNull(current).bytes()) })
            assertEquals(1, aliases().size)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun key(value: String) = requireNotNull(OpenAiApiKey.parse(value))

    private fun assertKey(expected: String, value: OpenAiApiKey?) {
        assertNotNull(value)
        assertArrayEquals(expected.toByteArray(Charsets.UTF_8), requireNotNull(value).bytes())
    }

    private fun record() = File(context.noBackupFilesDir, "androidfly-openai-key-$namespace.bin")
    private fun pending() = File(context.noBackupFilesDir, "androidfly-openai-key-$namespace.bin.pending")
    private fun aliasPrefix() = "dev.androidfly.openai.key.$namespace."
    private fun androidKeys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun aliases() = Collections.list(androidKeys().aliases()).filter { it.startsWith(aliasPrefix()) }
}
