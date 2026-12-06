package gg.scala.universe.schema

/**
 * Represents an API key for authenticating REST API requests.
 *
 * @param keyId Human-readable identifier for the key (e.g., "master-key", "wrapper-1").
 * @param token The actual bearer token used in the Authorization header.
 * @param permission Access level granted by this key.
 */
data class ApiKey(
    val keyId: String,
    val token: String,
    val permission: ApiPermission
)

/**
 * Access level granted by an [ApiKey].
 *
 * Levels are hierarchical: a key also grants everything below its own level,
 * so a [WRITE] key can call [READ] endpoints. Use [atLeast] to compare levels.
 *
 * - [PUBLIC] — status and metrics endpoints only.
 * - [READ] — GET and inspection endpoints (instances, logs, configurations, templates, nodes, cluster).
 * - [WRITE] — instance lifecycle, configurations, templates and other mutable resources.
 * - [ADMIN] — console commands, instance command execution, node reload/shutdown, cluster operations and API key management.
 * - [ALL] — backward-compatible alias for [ADMIN]; it has the same rank.
 */
enum class ApiPermission(val rank: Int) {
    PUBLIC(0),
    READ(1),
    WRITE(2),
    ADMIN(3),
    ALL(3);

    /** Returns `true` when this permission grants at least the level of [other]. */
    fun atLeast(other: ApiPermission): Boolean = rank >= other.rank

    companion object {
        /**
         * Maps a stored permission name to an [ApiPermission].
         *
         * Unknown or legacy values fail closed to [PUBLIC] instead of throwing,
         * so a malformed database row can never grant more than public access.
         */
        fun fromStorage(raw: String?): ApiPermission =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: PUBLIC
    }
}
