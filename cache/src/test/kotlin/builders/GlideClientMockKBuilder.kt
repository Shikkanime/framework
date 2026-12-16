package fr.shikkanime.cache.builders

import fr.shikkanime.core.TestBuilder
import glide.api.GlideClient
import io.mockk.mockk

class GlideClientMockKBuilder : TestBuilder<GlideClient> {
    /**
     * Builds a mocked [GlideClient] instance.
     *
     * @return Configured [GlideClient] mock.
     * @see [GlideClient]
     */
    override fun build(): GlideClient =
        mockk<GlideClient>()
}
