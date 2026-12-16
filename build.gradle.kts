plugins {
    id("kotlin-linter")
}

kotlinLinter {
    unusedFunctions {
        // Framework public functions are library entrypoints consumed by downstream projects.
        checkPublic.set(false)
    }

    conventions {
        forbiddenPathSegments.add("/kotlin/fr/shikkanime/")
    }
}
