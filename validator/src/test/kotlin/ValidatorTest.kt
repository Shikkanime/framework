package fr.shikkanime.validator

import fr.shikkanime.validator.exceptions.ObjectNotValidException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ValidatorTest {

    data class SampleNotNullDto(
        @NotNull("Name cannot be null")
        val name: String?
    )

    data class SampleNotBlankDto(
        @NotBlank("Code cannot be blank")
        val code: String?
    )

    data class SampleNotEmptyDto(
        @NotEmpty("Items cannot be empty")
        val items: List<String>?
    )

    data class SampleRangeDto(
        @Min(1, "Page starts at 1")
        @Max(20, "Size ends at 20")
        val value: Int?
    )

    @RequireAtLeastOneValid("Provide at least one detail")
    data class SampleAtLeastOneDto(
        val fieldA: String?,
        val fieldB: String?
    )

    @Nested
    @DisplayName("tests for NotNull constraint")
    inner class NotNullTests {
        @Test
        @DisplayName("should pass validation when field is not null")
        fun `should pass validation when field is not null`() {
            // Given
            val dto = SampleNotNullDto(name = "Shikkanime")

            // When & Then
            assertDoesNotThrow { Validator.validate(dto) }
        }

        @Test
        @DisplayName("should throw exception when field is null")
        fun `should throw exception when field is null`() {
            // Given
            val dto = SampleNotNullDto(name = null)

            // When & Then
            val exception = assertThrows(ObjectNotValidException::class.java) {
                Validator.validate(dto)
            }
            assertTrue(exception.message.contains("Name cannot be null"))
        }
    }

    @Nested
    @DisplayName("tests for NotBlank constraint")
    inner class NotBlankTests {
        @ParameterizedTest
        @ValueSource(strings = ["XYZ123", "Valid Code", "12345"])
        @DisplayName("should pass validation when string is not blank")
        fun `should pass validation when string is not blank`(validCode: String) {
            // Given
            val dto = SampleNotBlankDto(code = validCode)

            // When & Then
            assertDoesNotThrow { Validator.validate(dto) }
        }

        @ParameterizedTest
        @ValueSource(strings = ["", "   ", "\t\n"])
        @DisplayName("should throw exception when string is blank or whitespace")
        fun `should throw exception when string is blank or whitespace`(blankCode: String) {
            // Given
            val dto = SampleNotBlankDto(code = blankCode)

            // When & Then
            val exception = assertThrows(ObjectNotValidException::class.java) {
                Validator.validate(dto)
            }
            assertTrue(exception.message.contains("Code cannot be blank"))
        }
    }

    @Nested
    @DisplayName("tests for NotEmpty constraint")
    inner class NotEmptyTests {
        @Test
        @DisplayName("should pass validation when collection is non-empty")
        fun `should pass validation when collection is non-empty`() {
            // Given
            val dto = SampleNotEmptyDto(items = listOf("item1"))

            // When & Then
            assertDoesNotThrow { Validator.validate(dto) }
        }

        @Test
        @DisplayName("should throw exception when collection is empty")
        fun `should throw exception when collection is empty`() {
            // Given
            val dto = SampleNotEmptyDto(items = emptyList())

            // When & Then
            val exception = assertThrows(ObjectNotValidException::class.java) {
                Validator.validate(dto)
            }
            assertTrue(exception.message.contains("Items cannot be empty"))
        }
    }

    @Nested
    @DisplayName("tests for RequireAtLeastOneValid constraint")
    inner class RequireAtLeastOneValidTests {
        @Test
        @DisplayName("should pass validation when at least one field is non-null")
        fun `should pass validation when at least one field is non-null`() {
            // Given
            val dto = SampleAtLeastOneDto(fieldA = "value", fieldB = null)

            // When & Then
            assertDoesNotThrow { Validator.validate(dto) }
        }

        @Test
        @DisplayName("should throw exception when all fields are null")
        fun `should throw exception when all fields are null`() {
            // Given
            val dto = SampleAtLeastOneDto(fieldA = null, fieldB = null)

            // When & Then
            val exception = assertThrows(ObjectNotValidException::class.java) {
                Validator.validate(dto)
            }
            assertTrue(exception.message.contains("Provide at least one detail"))
        }
    }

    @Nested
    @DisplayName("tests for Min and Max constraints")
    inner class RangeTests {
        @Test
        @DisplayName("should pass validation on both bounds")
        fun `should pass validation on both bounds`() {
            // Given
            val atMinimum = SampleRangeDto(value = 1)
            val atMaximum = SampleRangeDto(value = 20)

            // When / Then
            assertDoesNotThrow { Validator.validate(atMinimum) }
            assertDoesNotThrow { Validator.validate(atMaximum) }
        }

        @Test
        @DisplayName("should refuse a value below the minimum")
        fun `should refuse a value below the minimum`() {
            // Given
            val dto = SampleRangeDto(value = 0)

            // When
            val exception = assertThrows<ObjectNotValidException> { Validator.validate(dto) }

            // Then
            assertTrue(exception.message!!.contains("Page starts at 1"))
        }

        @Test
        @DisplayName("should refuse a value above the maximum")
        fun `should refuse a value above the maximum`() {
            // Given
            val dto = SampleRangeDto(value = 21)

            // When
            val exception = assertThrows<ObjectNotValidException> { Validator.validate(dto) }

            // Then
            assertTrue(exception.message!!.contains("Size ends at 20"))
        }

        @Test
        @DisplayName("should ignore a null value")
        fun `should ignore a null value`() {
            // Given
            val dto = SampleRangeDto(value = null)

            // When / Then
            assertDoesNotThrow { Validator.validate(dto) }
        }
    }
}
