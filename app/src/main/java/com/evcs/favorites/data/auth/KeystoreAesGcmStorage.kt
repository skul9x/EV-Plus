package com.evcs.favorites.data.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Symmetric authenticated encryption contract for [KeystoreAesGcmStorage].
 * Allows injecting deterministic ciphers in pure JVM unit tests.
 */
interface SecretCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertextWithIv: ByteArray): ByteArray
    fun deleteKey() {}
}

/**
 * Android Keystore `AES/GCM/NoPadding` (256-bit) implementation of [SecretCipher].
 * Prepends a fresh 12-byte random IV to each ciphertext payload.
 */
class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : SecretCipher {

    companion object {
        const val DEFAULT_KEY_ALIAS = "evplus_keystore_aes_gcm_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val KEY_SIZE_BITS = 256
    }

    private val lock = Any()

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.getKey(keyAlias, null)?.let { existing ->
            return existing as SecretKey
        }

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    override fun encrypt(plaintext: ByteArray): ByteArray = synchronized(lock) {
        val secretKey = getOrCreateSecretKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        require(iv.size == IV_LENGTH_BYTES) {
            "Expected $IV_LENGTH_BYTES-byte GCM IV, got ${iv.size}"
        }
        val ciphertext = cipher.doFinal(plaintext)
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        combined
    }

    override fun decrypt(ciphertextWithIv: ByteArray): ByteArray = synchronized(lock) {
        if (ciphertextWithIv.size <= IV_LENGTH_BYTES) {
            throw GeneralSecurityException("Invalid encrypted payload length: ${ciphertextWithIv.size}")
        }
        val secretKey = getOrCreateSecretKey()
        val iv = ciphertextWithIv.copyOfRange(0, IV_LENGTH_BYTES)
        val ciphertext = ciphertextWithIv.copyOfRange(IV_LENGTH_BYTES, ciphertextWithIv.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        cipher.doFinal(ciphertext)
    }

    override fun deleteKey() {
        synchronized(lock) {
            runCatching {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (keyStore.containsAlias(keyAlias)) {
                    keyStore.deleteEntry(keyAlias)
                }
            }
        }
    }
}

/**
 * Encrypted [SessionStorage] backed by Jetpack `DataStore<Preferences>` and [SecretCipher].
 *
 * - Keeps an in-memory [ConcurrentHashMap] cache for fast non-blocking reads/writes.
 * - Hydrates encrypted entries asynchronously in [warmUp].
 * - Enforces strict **fail-closed** recovery on `AEADBadTagException` / `GeneralSecurityException`:
 *   clears in-memory cache, deletes the Keystore key, wipes DataStore, and invokes [onCorruptionReset]
 *   without ever falling back to plaintext `SharedPreferences`.
 */
class KeystoreAesGcmStorage(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher,
    private val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onCorruptionReset: () -> Unit = {},
    private val legacyCleanup: () -> Unit = {}
) : SessionStorage {

    private val cache = ConcurrentHashMap<String, String>()
    private val writeMutex = Mutex()
    private val warmUpLock = Any()

    @Volatile
    private var warmUpDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var lastWriteJob: kotlinx.coroutines.Job? = null

    override suspend fun warmUp() {
        val deferred: CompletableDeferred<Unit>
        val shouldExecute: Boolean
        synchronized(warmUpLock) {
            val existing = warmUpDeferred
            if (existing != null) {
                deferred = existing
                shouldExecute = false
            } else {
                deferred = CompletableDeferred()
                warmUpDeferred = deferred
                shouldExecute = true
            }
        }

        if (!shouldExecute) {
            deferred.await()
            return
        }

        try {
            runCatching { legacyCleanup() }
            val prefs = dataStore.data.first()
            val decryptedEntries = mutableMapOf<String, String>()
            for ((prefKey, rawValue) in prefs.asMap()) {
                val encoded = rawValue as? String ?: continue
                val encryptedBytes = Base64.getDecoder().decode(encoded)
                val plaintextBytes = cipher.decrypt(encryptedBytes)
                decryptedEntries[prefKey.name] = plaintextBytes.decodeToString()
            }
            for ((k, v) in decryptedEntries) {
                cache.putIfAbsent(k, v)
            }
            deferred.complete(Unit)
        } catch (e: CancellationException) {
            synchronized(warmUpLock) {
                if (warmUpDeferred === deferred) {
                    warmUpDeferred = null
                }
            }
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            // Fail-closed recovery: wipe corrupted encrypted state and never fall back to plaintext.
            performFailClosedReset()
            deferred.complete(Unit)
        }
    }

    private suspend fun performFailClosedReset() {
        cache.clear()
        runCatching { cipher.deleteKey() }
        runCatching {
            writeMutex.withLock {
                dataStore.edit { it.clear() }
            }
        }
        runCatching { onCorruptionReset() }
    }

    override fun getString(key: String): String? = cache[key]

    override fun putString(key: String, value: String?) {
        if (value == null) {
            remove(key)
            return
        }
        cache[key] = value
        lastWriteJob = ioScope.launch {
            writeMutex.withLock {
                try {
                    val encryptedBytes = cipher.encrypt(value.encodeToByteArray())
                    val encoded = Base64.getEncoder().encodeToString(encryptedBytes)
                    dataStore.edit { prefs ->
                        prefs[stringPreferencesKey(key)] = encoded
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Fail-closed: if encryption fails, do not persist plaintext.
                }
            }
        }
    }

    override fun remove(key: String) {
        cache.remove(key)
        lastWriteJob = ioScope.launch {
            writeMutex.withLock {
                try {
                    dataStore.edit { prefs ->
                        prefs.remove(stringPreferencesKey(key))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun clear() {
        cache.clear()
        lastWriteJob = ioScope.launch {
            writeMutex.withLock {
                try {
                    dataStore.edit { prefs ->
                        prefs.clear()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Awaits the most recently scheduled DataStore write operation (useful for deterministic testing).
     */
    suspend fun awaitPendingWrites() {
        lastWriteJob?.join()
    }

    companion object {
        const val DATASTORE_FILE_NAME = "evcs_secure_session_ds.preferences_pb"
        const val LEGACY_PLAINTEXT_PREFS_NAME = "evcs_session_prefs"

        @Volatile
        private var instance: KeystoreAesGcmStorage? = null

        fun getInstance(context: Context): KeystoreAesGcmStorage {
            return instance ?: synchronized(this) {
                instance ?: createForContext(context.applicationContext ?: context).also {
                    instance = it
                }
            }
        }

        private fun createForContext(appContext: Context): KeystoreAesGcmStorage {
            val baseFilesDir = appContext.filesDir
                ?: Files.createTempDirectory("evplus_datastore_test").toFile()
            val datastoreFile = File(File(baseFilesDir, "datastore"), DATASTORE_FILE_NAME)
            val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val cipher = AndroidKeystoreAesGcmCipher()

            val dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = ioScope,
                produceFile = { datastoreFile }
            )

            val purgeLegacyPlaintext = {
                deleteSharedPreferencesCompat(appContext, LEGACY_PLAINTEXT_PREFS_NAME)
            }

            return KeystoreAesGcmStorage(
                dataStore = dataStore,
                cipher = cipher,
                ioScope = ioScope,
                onCorruptionReset = {
                    runCatching {
                        if (datastoreFile.exists()) {
                            datastoreFile.delete()
                        }
                    }
                    purgeLegacyPlaintext()
                },
                legacyCleanup = purgeLegacyPlaintext
            )
        }

        private fun deleteSharedPreferencesCompat(context: Context, name: String) {
            runCatching { context.deleteSharedPreferences(name) }
            runCatching {
                val filesDir = context.filesDir ?: return@runCatching
                val xmlFile = File(File(filesDir.parentFile, "shared_prefs"), "$name.xml")
                if (xmlFile.exists()) {
                    xmlFile.delete()
                }
            }
        }

        internal fun resetInstanceForTesting() {
            synchronized(this) {
                instance = null
            }
        }
    }
}
