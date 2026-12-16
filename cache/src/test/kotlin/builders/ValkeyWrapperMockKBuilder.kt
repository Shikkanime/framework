package fr.shikkanime.cache.builders

import fr.shikkanime.cache.ValkeyWrapper
import fr.shikkanime.core.TestBuilder
import io.mockk.mockk

class ValkeyWrapperMockKBuilder(
    configuration: ValkeyWrapperMockKBuilder.() -> Unit = {}
) : TestBuilder<ValkeyWrapper> {
    var relaxed: Boolean = false

    init {
        configuration(this)
    }

    /**
     * Builds a mocked [ValkeyWrapper] instance.
     *
     * @return Configured [ValkeyWrapper] mock.
     * @see [ValkeyWrapper]
     */
    override fun build(): ValkeyWrapper =
        mockk<ValkeyWrapper>(relaxed = relaxed)
}
