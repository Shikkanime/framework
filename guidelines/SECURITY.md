# Security Guide

- **Validate all inputs**: Controller inputs must be validated using `@Valid` and `Validator`.
- **Sanitize Exception Output**: Never return raw exception tracebacks or SQL syntax errors to clients. Convert errors to `ErrorMessageDto` or `MessageDto`.
- **Log Hygiene**: `LoggerFactory` must never format or log passwords, authentication tokens, API keys, or personal identifiers.
- **Reflection Boundaries**: In `validator` and `ktor`, invoke reflection safely (`KProperty.call`, `Method.invoke`) handling potential access or invocation exceptions gracefully.
- **Pinned JWT Verification (RFC 8725)**: `JwtConfig` and `JwtTokenService` forbid `Algorithm.none()`, enforce `iss`/`aud`/`sub`/`exp`/`jti`, and separate `access` vs `refresh` tokens via `token_type`.
- **Refresh Token Hashing & Reuse Detection (RFC 9700)**: Only SHA-256 hex digests cross `RefreshTokenStore`; replaying a consumed refresh token revokes its entire family.
- **Constant-Time Key Verification**: Static API keys are hashed and verified across all entries using `MessageDigest.isEqual` without short-circuiting.
- **Uniform Auth Challenges**: Default HTTP 401/403 responses are identical across failure causes to avoid leaking token validation or key-matching oracles, and authorization runs before `@RequestBody` deserialization.
