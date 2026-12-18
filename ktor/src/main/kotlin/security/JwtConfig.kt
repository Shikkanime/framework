package fr.shikkanime.ktor.security

import com.auth0.jwt.algorithms.Algorithm
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * Static configuration of the JWT issuance and verification machinery.
 *
 * @property algorithm pinned signing algorithm (RFC 8725 §3.1). Tokens whose header declares any
 * other algorithm are rejected, and `"none"` is forbidden.
 * @property issuer required `iss` claim stamped on issued tokens and asserted on verification.
 * @property audience required `aud` claim stamped on issued tokens and asserted on verification.
 * @property realm realm identifier associated with this JWT configuration.
 * @property accessTtl lifetime of issued access tokens (short-lived by default).
 * @property refreshTtl lifetime of issued refresh tokens (must exceed [accessTtl]).
 * @property leewaySeconds clock-skew tolerance in seconds applied to time-based claims.
 */
data class JwtConfig(
    val algorithm: Algorithm,
    val issuer: String,
    val audience: String,
    val realm: String = "Shikkanime",
    val accessTtl: Duration = 15.minutes,
    val refreshTtl: Duration = 30.days,
    val leewaySeconds: Long = 0L
) {
    internal companion object {
        const val CLAIM_TOKEN_TYPE: String = "token_type"
        const val CLAIM_ROLES: String = "roles"
        const val CLAIM_SCOPES: String = "scopes"
        const val TOKEN_TYPE_ACCESS: String = "access"
        const val TOKEN_TYPE_REFRESH: String = "refresh"
        val RESERVED_CLAIMS: Set<String> = setOf(
            "sub",
            "iss",
            "aud",
            "exp",
            "iat",
            "nbf",
            "jti",
            CLAIM_TOKEN_TYPE,
            CLAIM_ROLES,
            CLAIM_SCOPES
        )
    }

    init {
        require(!algorithm.name.equals("none", ignoreCase = true)) {
            "The unsecured none algorithm is forbidden (RFC 8725 §3.2)"
        }
        require(issuer.isNotBlank()) { "Issuer cannot be blank" }
        require(audience.isNotBlank()) { "Audience cannot be blank" }
        require(realm.isNotBlank()) { "Realm cannot be blank" }
        require(accessTtl.isPositive()) { "Access token TTL must be positive" }
        require(refreshTtl > accessTtl) { "Refresh token TTL must exceed access token TTL" }
        require(leewaySeconds >= 0L) { "Leeway cannot be negative" }
    }
}
