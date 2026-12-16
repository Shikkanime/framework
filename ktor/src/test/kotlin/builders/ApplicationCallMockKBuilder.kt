package fr.shikkanime.ktor.builders

import fr.shikkanime.core.TestBuilder
import io.ktor.server.application.ApplicationCall
import io.mockk.every
import io.mockk.mockk

class ApplicationCallMockKBuilder(
    configuration: ApplicationCallMockKBuilder.() -> Unit = {}
) : TestBuilder<ApplicationCall> {
    var queryParameters: Map<String, String?> = emptyMap()
    var pathParameters: Map<String, String?> = emptyMap()
    var headers: Map<String, String?> = emptyMap()

    init {
        configuration(this)
    }

    /**
     * Builds a relaxed [ApplicationCall] mock with configured query, path, and header values.
     *
     * @return Configured [ApplicationCall] mock.
     * @see [ApplicationCall]
     */
    override fun build(): ApplicationCall {
        val mockK = mockk<ApplicationCall>(relaxed = true)
        for ((key, value) in queryParameters)
            every { mockK.request.queryParameters[key] } returns value
        for ((key, value) in pathParameters)
            every { mockK.parameters[key] } returns value
        for ((key, value) in headers)
            every { mockK.request.headers[key] } returns value
        return mockK
    }
}
