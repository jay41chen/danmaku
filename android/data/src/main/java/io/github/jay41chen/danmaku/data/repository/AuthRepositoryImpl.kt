package io.github.jay41chen.danmaku.data.repository

import android.util.Log
import io.github.jay41chen.danmaku.data.local.AuthToken
import io.github.jay41chen.danmaku.data.local.TokenLocalDataSource
import io.github.jay41chen.danmaku.data.remote.AuthApi
import io.github.jay41chen.danmaku.data.remote.dto.ErrorResponse
import io.github.jay41chen.danmaku.data.remote.dto.LoginRequest
import io.github.jay41chen.danmaku.data.remote.dto.toModel
import io.github.jay41chen.danmaku.domain.model.LoginResult
import io.github.jay41chen.danmaku.domain.repository.AuthRepository
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import java.time.Clock
import java.time.Duration
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

private const val TAG = "AuthRepository"

internal class AuthRepositoryImpl @Inject constructor(
    private val remoteSource: AuthApi,
    private val localSource: TokenLocalDataSource,
    private val clock: Clock,
    private val errorJson: Json,
) : AuthRepository {
    override suspend fun login(username: String, password: String): LoginResult {
        // 預期中的失敗各自轉成 LoginResult；最後兩個 catch 是保底，見下方註解
        return try {
            val response = remoteSource.login(LoginRequest(username, password))
            val token = AuthToken(
                accessToken = response.accessToken,
                refreshToken = response.refreshToken,
                // server 給相對秒數；在收到 response 的當下換成絕對時間，重開 app 後才有意義
                expiresAtMillis = clock.millis() + Duration.ofSeconds(response.expiresIn).toMillis(),
            )
            localSource.save(token)
            LoginResult.Success(response.user.toModel())
        } catch (e: HttpException) {
            e.toLoginResult()
        } catch (e: IOException) {
            LoginResult.NetworkError
        } catch (e: SerializationException) {
            LoginResult.Other(code = null)
        } catch (e: CancellationException) {
            // 取消要往外丟，coroutine 才會停；必須排在 catch Exception 前面
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "login failed unexpectedly", e)
            LoginResult.Other(code = null)
        }
    }


    private fun HttpException.toLoginResult(): LoginResult {
        val status = code()
        if (status == 429) {
            // server 保證 ≥ 1；header 缺或壞時保守用 1
            val seconds =
                response()?.headers()?.get("Retry-After")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            return LoginResult.RateLimited(seconds)
        }
        if (status == 503) return LoginResult.Unavailable
        val code = errorCode()
        return if (status == 400 && code == "invalid_credentials") {
            LoginResult.InvalidCredentials
        } else {
            LoginResult.Other(code)
        }
    }

    private fun HttpException.errorCode(): String? {
        val body = response()?.errorBody()?.string()
        if (body.isNullOrBlank()) return null
        return try {
            errorJson.decodeFromString<ErrorResponse>(body).error.code
        } catch (e: SerializationException) {
            null
        } catch (e: IOException) {
            null
        }
    }
}

