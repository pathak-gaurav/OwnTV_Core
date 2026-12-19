package tv.own.owntv.core.database.dao

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.entity.SourceEntity

/** Keep the provider API and portable backups independent of this TV's key. */
internal class ProtectedSources(private val dao: SourceDao) : SourceDao by dao {
    private companion object {
        const val PREFIX = "owntv:sealed:v1:"
        const val ALIAS = "owntv-source-v1"
        val key: SecretKey by lazy {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
        }
    }

    private fun seal(text: String?): String? {
        if (text.isNullOrEmpty()) return text
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return PREFIX + Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun open(text: String?): String? {
        if (text == null || !text.startsWith(PREFIX)) return text
        return runCatching {
            val bytes = Base64.decode(text.substring(PREFIX.length), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        }.getOrNull()
    }

    private fun SourceEntity.sealedCopy() = copy(username = seal(username), password = seal(password))

    private suspend fun read(row: SourceEntity): SourceEntity {
        val plain = row.copy(username = open(row.username), password = open(row.password))
        if (listOf(row.username, row.password).any { !it.isNullOrEmpty() && !it.startsWith(PREFIX) } &&
            plain.username == row.username && plain.password == row.password) {
            // Upgrade an old row only if another editor has not already changed it.
            val encrypted = plain.sealedCopy()
            dao.protectCredentials(row.id, row.username, row.password, encrypted.username, encrypted.password)
        }
        return plain
    }

    override suspend fun insert(source: SourceEntity) = withContext(Dispatchers.IO) { dao.insert(source.sealedCopy()) }
    override suspend fun update(source: SourceEntity) = withContext(Dispatchers.IO) { dao.update(source.sealedCopy()) }
    override suspend fun getById(id: Long) = withContext(Dispatchers.IO) { dao.getById(id)?.let { read(it) } }
    override suspend fun getAllOnce() = withContext(Dispatchers.IO) { dao.getAllOnce().map { read(it) } }
    override fun observeAll() = dao.observeAll().map { rows -> rows.map { read(it) } }.flowOn(Dispatchers.IO)
    override fun observeForProfile(profileId: Long) =
        dao.observeForProfile(profileId).map { rows -> rows.map { read(it) } }.flowOn(Dispatchers.IO)
}
