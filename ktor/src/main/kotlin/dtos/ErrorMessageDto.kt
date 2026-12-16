package fr.shikkanime.ktor.dtos

import kotlinx.serialization.Serializable

/**
 * Serializable error payload returned for validation and unexpected controller failures.
 *
 * @property status error category, fixed to [MessageDto.Status.ERROR] by default.
 * @property message human-readable error description.
 */
@Serializable
data class ErrorMessageDto(
    override val status: Status = Status.ERROR,
    override val message: String
) : MessageDto()
