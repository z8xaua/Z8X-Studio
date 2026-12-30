package dev.z8x.animator

/** Fill both values with the public release repository before building Z8X. */
internal object UpdateConfig {
    const val GITHUB_OWNER = "z8xaua"
    const val GITHUB_REPO = "Z8X-Studio"

    val repository: String?
        get() {
            val segment = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]*")
            if (!segment.matches(GITHUB_OWNER) || !segment.matches(GITHUB_REPO)) return null
            return "$GITHUB_OWNER/$GITHUB_REPO"
        }
}
