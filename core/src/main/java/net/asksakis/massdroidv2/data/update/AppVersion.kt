package net.asksakis.massdroidv2.data.update

/**
 * A version name of the app, in the order the versions come out: `X.Y.Z` for a release, and
 * `X.Y.Z-dev` or `X.Y.Z-dev.N` for a build on the way to it. A dev build of X.Y.Z comes before
 * the release X.Y.Z and after every earlier release. One without a number (a local build)
 * comes before the numbered ones.
 */
internal data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    /** Null for a release, else the number of the dev build. */
    val devBuild: Int? = null
) : Comparable<AppVersion> {

    override fun compareTo(other: AppVersion): Int = compareValuesBy(
        this,
        other,
        AppVersion::major,
        AppVersion::minor,
        AppVersion::patch,
        { it.devBuild ?: Int.MAX_VALUE }
    )

    companion object {
        private const val UNNUMBERED_DEV_BUILD = 0
        private const val DEV_GROUP = 4
        private const val DEV_NUMBER_GROUP = 5

        /** At most nine digits each, so that every number fits an Int. */
        private val PATTERN = Regex("""v?(\d{1,9})\.(\d{1,9})\.(\d{1,9})(-dev(?:\.(\d{1,9}))?)?""")

        /** Reads a version name or a release tag, or returns null when it is neither. */
        fun parse(name: String): AppVersion? {
            val match = PATTERN.matchEntire(name.trim()) ?: return null
            val (major, minor, patch) = match.destructured
            val isDev = match.groups[DEV_GROUP] != null
            val devNumber = match.groups[DEV_NUMBER_GROUP]?.value?.toInt() ?: UNNUMBERED_DEV_BUILD
            return AppVersion(
                major = major.toInt(),
                minor = minor.toInt(),
                patch = patch.toInt(),
                devBuild = devNumber.takeIf { isDev }
            )
        }

        /** Whether [latest] came out after [current]. A name that cannot be read is never newer. */
        fun isNewer(current: String, latest: String): Boolean {
            val currentVersion = parse(current)
            val latestVersion = parse(latest)
            return currentVersion != null && latestVersion != null && latestVersion > currentVersion
        }
    }
}
