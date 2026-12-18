package fr.shikkanime.ktor.security

import kotlinx.serialization.Serializable

/**
 * Application identity claims embedded into a JWT issued by [JwtTokenService].
 *
 * @property subject non-blank stable subject identifier stored in the `sub` claim.
 * @property roles role names stored in the `roles` claim.
 * @property scopes permission scopes stored in the `scopes` claim.
 * @property claims additional custom string claims (cannot collide with reserved JWT claims).
 */
data class JwtIdentity(
    val subject: String,
    val roles: Set<String> = emptySet(),
    val scopes: Set<String> = emptySet(),
    val claims: Map<String, String> = emptyMap()
) {
    init {
        require(subject.isNotBlank()) { "Subject cannot be blank" }
        val collisions = claims.keys intersect JwtConfig.RESERVED_CLAIMS
        require(collisions.isEmpty()) { "Custom claims collide with reserved claims: $collisions" }
    }
}

/**
 * Verified view of a decoded JWT token, decoupled from the underlying JWT library.
 *
 * @property subject verified `sub` claim identifying the authenticated subject.
 * @property roles verified role names carried by the `roles` claim.
 * @property scopes verified permission scopes carried by the `scopes` claim.
 * @property claims custom string claims present on the token (excluding reserved JWT claims).
 * @property tokenId unique `jti` token identifier, if present.
 * @property issuedAt issuance timestamp in epoch milliseconds, if present.
 * @property expiresAt expiration timestamp in epoch milliseconds.
 */
data class VerifiedJwt(
    val subject: String,
    val roles: Set<String>,
    val scopes: Set<String>,
    val claims: Map<String, String>,
    val tokenId: String?,
    val issuedAt: Long?,
    val expiresAt: Long
) {
    /**
     * Converts this verified JWT into a [DefaultAuthPrincipal] attributed to [provider].
     *
     * @param provider name of the authenticating provider.
     * @return a [DefaultAuthPrincipal] populated with the verified subject, roles, scopes, and claims.
     */
    fun toDefaultPrincipal(provider: String): DefaultAuthPrincipal =
        DefaultAuthPrincipal(
            subject = subject,
            roles = roles,
            scopes = scopes,
            provider = provider,
            attributes = claims
        )
}

/**
 * Wire pair of an access token and its companion single-use refresh token.
 *
 * @property accessToken short-lived token sent on API requests.
 * @property refreshToken long-lived token used exclusively for rotation.
 */
@Serializable
data class TokenPair(
    val accessToken: String,
    val refreshToken: String
)
