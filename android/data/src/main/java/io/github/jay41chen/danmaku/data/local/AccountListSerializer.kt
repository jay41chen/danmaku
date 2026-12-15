package io.github.jay41chen.danmaku.data.local

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import io.github.jay41chen.danmaku.domain.model.User
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

// 存檔格式：domain 的 User 和 AuthToken 都沒有 @Serializable，所以用這組私有的 surrogate 當檔案內容，欄位改名不會動到 domain
@Serializable
private class AccountFile(val accounts: List<AccountEntry> = emptyList())

@Serializable
private class AccountEntry(
    val userId: Long,
    val username: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtMillis: Long,
)

private fun StoredAccount.toEntry() = AccountEntry(
    userId = user.id,
    username = user.username,
    accessToken = token.accessToken,
    refreshToken = token.refreshToken,
    expiresAtMillis = token.expiresAtMillis,
)

private fun AccountEntry.toStoredAccount() = StoredAccount(
    user = User(id = userId, username = username),
    token = AuthToken(accessToken, refreshToken, expiresAtMillis),
)

// DataStore<List<StoredAccount>> 的檔案格式：JSON。壞掉的檔案丟 CorruptionException，交給 ReplaceFileCorruptionHandler 換成空清單
internal object AccountListSerializer : Serializer<List<StoredAccount>> {
    private val json = Json { ignoreUnknownKeys = true }

    override val defaultValue: List<StoredAccount> = emptyList()

    override suspend fun readFrom(input: InputStream): List<StoredAccount> {
        return try {
            json.decodeFromString<AccountFile>(input.readBytes().decodeToString())
                .accounts.map { it.toStoredAccount() }
        } catch (e: SerializationException) {
            throw corruption(e)
        } catch (e: IllegalArgumentException) {
            throw corruption(e)
        }
    }

    // 不把原例外當 cause、也不放它的 message：kotlinx 的錯誤訊息可能引用一段輸入 JSON，裡面有 token；只留例外類別名
    private fun corruption(e: Exception) = CorruptionException("無法讀取 accounts.json（${e::class.simpleName}）")

    override suspend fun writeTo(t: List<StoredAccount>, output: OutputStream) {
        output.write(json.encodeToString(AccountFile(t.map { it.toEntry() })).encodeToByteArray())
    }
}
