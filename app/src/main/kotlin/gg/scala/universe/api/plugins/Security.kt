package gg.scala.universe.api.plugins

import com.google.inject.Inject
import com.google.inject.Singleton
import gg.scala.universe.console.log
import gg.scala.universe.db.DatabaseProvider
import gg.scala.universe.schema.ApiKey
import gg.scala.universe.schema.ApiPermission
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * In-memory cache for API keys with TTL-based invalidation.
 *
 * Keys are cached for 15 seconds before re-fetching from the database.
 */
@Singleton
class ApiKeyCache @Inject constructor(private val database: DatabaseProvider) {
    private data class CachedEntry(val key: ApiKey?, val timestamp: Long)

    private val cache = ConcurrentHashMap<String, CachedEntry>()
    private val ttlMs = 15_000L // 15 seconds
    private val MAX_TOKEN_LENGTH = 256

    fun getByToken(token: String): ApiKey? {
        if (token.length > MAX_TOKEN_LENGTH) return null

        val cached = cache[token]
        if (cached != null && System.currentTimeMillis() - cached.timestamp < ttlMs) {
            return cached.key
        }

        val key = database.getApiKeyByToken(token)
        // Only cache hits so random invalid tokens cannot grow the map.
        if (key != null) {
            cache[token] = CachedEntry(key, System.currentTimeMillis())
        }
        return key
    }

    fun invalidate(token: String) {
        cache.remove(token)
    }

    fun invalidateAll() {
        cache.clear()
    }
}

/**
 * Resolves [token] to an [ApiKey] and checks it against [minimum].
 *
 * When [minimum] is `null` any valid key is accepted (the "public" provider).
 */
private fun authorize(cache: ApiKeyCache, token: String, minimum: ApiPermission?): ApiKey? {
    val apiKey = cache.getByToken(token) ?: return null
    if (minimum != null && !apiKey.permission.atLeast(minimum)) return null
    return apiKey
}

fun Application.configureSecurity(cache: ApiKeyCache) {
    install(Authentication) {
        // Backward-compatible admin provider: ADMIN/ALL only.
        bearer("protected") {
            realm = "Access to protected endpoints"
            authenticate { tokenCredential ->
                authorize(cache, tokenCredential.token, ApiPermission.ADMIN)
            }
        }

        // Admin-level provider for console commands, shutdowns and cluster operations.
        bearer("admin") {
            realm = "Access to admin endpoints"
            authenticate { tokenCredential ->
                authorize(cache, tokenCredential.token, ApiPermission.ADMIN)
            }
        }

        // Write-level provider for instance lifecycle, configurations and templates.
        bearer("write") {
            realm = "Access to write endpoints"
            authenticate { tokenCredential ->
                authorize(cache, tokenCredential.token, ApiPermission.WRITE)
            }
        }

        // Read-level provider for GET/inspection endpoints. PUBLIC keys are rejected.
        bearer("read") {
            realm = "Access to read endpoints"
            authenticate { tokenCredential ->
                authorize(cache, tokenCredential.token, ApiPermission.READ)
            }
        }

        // Any valid key, including PUBLIC.
        bearer("public") {
            realm = "Access to public endpoints"
            authenticate { tokenCredential ->
                authorize(cache, tokenCredential.token, null)
            }
        }
    }
    log("Loaded Authentication with database-backed API keys")
}
