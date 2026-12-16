package fr.shikkanime.cache.builders

import fr.shikkanime.core.TestBuilder
import glide.api.models.GlideString
import io.mockk.every
import io.mockk.mockk

class GlideStringMockKBuilder(
    configuration: GlideStringMockKBuilder.() -> Unit = {}
) : TestBuilder<GlideString> {
    var bytes: ByteArray? = null

    init {
        configuration(this)
    }

    /**
     * Builds a mocked [GlideString] instance.
     *
     * @return Configured [GlideString] mock.
     * @see [GlideString]
     */
    override fun build(): GlideString {
        val mockK = mockk<GlideString>()
        bytes?.let { every { mockK.bytes } returns it }
        return mockK
    }
}
