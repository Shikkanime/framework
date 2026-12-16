package fr.shikkanime.validator

import fr.shikkanime.validator.exceptions.ObjectNotValidException
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.hasAnnotation
import kotlin.reflect.full.memberProperties

/**
 * Validates Kotlin objects by inspecting their runtime annotations and member property values.
 *
 * Supported constraints are [NotNull], [NotBlank], [NotEmpty], [Min], [Max], and [RequireAtLeastOneValid].
 * Validation collects every error before throwing an [ObjectNotValidException], allowing callers
 * to receive all detected violations in a single message.
 */
object Validator {
    /**
     * Evaluates the [NotNull] constraint declared on [kProperty].
     *
     * @param kProperty property whose annotations are inspected.
     * @param value current property value.
     * @return the annotation message when [value] is `null`, otherwise `null`.
     * @see [NotNull]
     */
    private fun notNullValidator(kProperty: KProperty<*>, value: Any?): String? {
        if (!kProperty.hasAnnotation<NotNull>())
            return null

        return kProperty.findAnnotation<NotNull>()!!.message
            .takeIf { value == null }
    }

    /**
     * Evaluates the [NotBlank] constraint declared on [kProperty].
     *
     * Values that do not implement [CharSequence], including `null`, are ignored.
     *
     * @param kProperty property whose annotations are inspected.
     * @param value current property value.
     * @return the annotation message when [value] is blank, otherwise `null`.
     * @see [NotBlank]
     */
    private fun notBlankValidator(kProperty: KProperty<*>, value: Any?): String? {
        if (value !is CharSequence)
            return null
        if (!kProperty.hasAnnotation<NotBlank>())
            return null

        return kProperty.findAnnotation<NotBlank>()!!.message
            .takeIf { value.isBlank() }
    }

    /**
     * Evaluates the [RequireAtLeastOneValid] constraint declared on [kClass].
     *
     * @param kClass class whose annotations are inspected.
     * @param validPropertiesCount number of non-null properties without validation errors.
     * @return the annotation message when no property is valid, otherwise `null`.
     * @see [RequireAtLeastOneValid]
     */
    private fun requireAtLeastOneValid(kClass: KClass<*>, validPropertiesCount: Int): String? {
        if (!kClass.hasAnnotation<RequireAtLeastOneValid>())
            return null

        return kClass.findAnnotation<RequireAtLeastOneValid>()!!.message
            .takeIf { validPropertiesCount == 0 }
    }

    /**
     * Evaluates the [NotEmpty] constraint declared on [kProperty].
     *
     * Values that are not collections, including `null`, are ignored.
     *
     * @param kProperty property whose annotations are inspected.
     * @param value current property value.
     * @return the annotation message when [value] is an empty collection, otherwise `null`.
     * @see [NotEmpty]
     */
    private fun notEmptyValidator(kProperty: KProperty<*>, value: Any?): String? {
        if (value !is Collection<*>)
            return null
        if (!kProperty.hasAnnotation<NotEmpty>())
            return null

        return kProperty.findAnnotation<NotEmpty>()!!.message
            .takeIf { value.isEmpty() }
    }

    /**
     * Returns the integral value carried by [value].
     *
     * [Min] and [Max] only constrain integral numbers: a string, an enumeration or a `null` value
     * is left to the other constraints.
     *
     * @param value runtime value of the validated property.
     * @return the value as a long, or `null` when it is not an integral number.
     * @see [minValidator]
     */
    private fun integralValue(value: Any?): Long? =
        when (value) {
            is Byte -> value.toLong()
            is Short -> value.toLong()
            is Int -> value.toLong()
            is Long -> value.toLong()
            else -> null
        }

    /**
     * Evaluates the [Min] constraint declared on [kProperty].
     *
     * @param kProperty property whose annotations are inspected.
     * @param value current property value.
     * @return the annotation message when the value is below the bound, otherwise `null`.
     * @see [Min]
     */
    private fun minValidator(kProperty: KProperty<*>, value: Any?): String? {
        val min = kProperty.findAnnotation<Min>() ?: return null
        val number = integralValue(value) ?: return null

        return min.message.takeIf { number < min.value.toLong() }
    }

    /**
     * Evaluates the [Max] constraint declared on [kProperty].
     *
     * @param kProperty property whose annotations are inspected.
     * @param value current property value.
     * @return the annotation message when the value is above the bound, otherwise `null`.
     * @see [Max]
     */
    private fun maxValidator(kProperty: KProperty<*>, value: Any?): String? {
        val max = kProperty.findAnnotation<Max>() ?: return null
        val number = integralValue(value) ?: return null

        return max.message.takeIf { number > max.value.toLong() }
    }

    /**
     * Validates every member property of [obj] and its class-level constraints.
     *
     * Property errors are collected and joined with `"; "`. A property counts toward
     * [RequireAtLeastOneValid] when its value is non-null and it produces no validation error.
     *
     * @param obj object to validate through Kotlin reflection.
     * @throws ObjectNotValidException when one or more constraints are violated.
     * @see [ObjectNotValidException]
     */
    fun validate(obj: Any) {
        val errors = mutableListOf<String>()
        val kClass = obj::class
        var validPropertiesCount = 0

        for (property in kClass.memberProperties) {
            val value = property.call(obj)
            val propertyErrors = mutableListOf<String>()
            notNullValidator(property, value)
                ?.let(propertyErrors::add)
            notBlankValidator(property, value)
                ?.let(propertyErrors::add)
            notEmptyValidator(property, value)
                ?.let(propertyErrors::add)
            minValidator(property, value)
                ?.let(propertyErrors::add)
            maxValidator(property, value)
                ?.let(propertyErrors::add)

            if (value != null && propertyErrors.isEmpty())
                validPropertiesCount++

            errors.addAll(propertyErrors)
        }

        requireAtLeastOneValid(kClass, validPropertiesCount)
            ?.let(errors::add)

        if (errors.isNotEmpty())
            throw ObjectNotValidException(errors.joinToString("; "))
    }
}