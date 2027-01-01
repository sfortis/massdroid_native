package net.asksakis.massdroidv2.data.update

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AppVersionTest {

    private fun isNewer(current: String, latest: String) = AppVersion.isNewer(current, latest)

    @Test
    fun `a later release is an update`() {
        assertThat(isNewer(current = "2.45.1", latest = "2.45.2")).isTrue()
        assertThat(isNewer(current = "2.45.1", latest = "2.46.0")).isTrue()
        assertThat(isNewer(current = "2.45.1", latest = "3.0.0")).isTrue()
    }

    @Test
    fun `the numbers are compared as numbers`() {
        assertThat(isNewer(current = "2.9.0", latest = "2.10.0")).isTrue()
        assertThat(isNewer(current = "2.10.0", latest = "2.9.0")).isFalse()
    }

    @Test
    fun `the same or an earlier release is not an update`() {
        assertThat(isNewer(current = "2.46.0", latest = "2.46.0")).isFalse()
        assertThat(isNewer(current = "2.46.0", latest = "2.45.9")).isFalse()
    }

    @Test
    fun `the release is an update for its own dev builds`() {
        assertThat(isNewer(current = "2.46.0-dev.342", latest = "2.46.0")).isTrue()
        assertThat(isNewer(current = "2.46.0-dev", latest = "2.46.0")).isTrue()
    }

    @Test
    fun `an earlier release is not an update for a dev build`() {
        assertThat(isNewer(current = "2.46.0-dev.342", latest = "2.45.1")).isFalse()
        assertThat(isNewer(current = "2.46.0-dev.342", latest = "2.45.2")).isFalse()
    }

    @Test
    fun `dev builds follow their number`() {
        assertThat(isNewer(current = "2.46.0-dev.99", latest = "2.46.0-dev.100")).isTrue()
        assertThat(isNewer(current = "2.46.0-dev", latest = "2.46.0-dev.1")).isTrue()
        assertThat(isNewer(current = "2.46.0-dev.400", latest = "2.46.1-dev.1")).isTrue()
    }

    @Test
    fun `a dev build is not an update for its release`() {
        assertThat(isNewer(current = "2.46.0", latest = "2.46.0-dev.342")).isFalse()
    }

    @Test
    fun `a release tag is read with its v`() {
        assertThat(AppVersion.parse("v2.46.0")).isEqualTo(AppVersion(2, 46, 0))
    }

    @Test
    fun `a name that is not a version is never an update`() {
        listOf("dev-latest", "", "Unknown", "2.46", "2.46.0-beta", "99999999999.0.0").forEach { name ->
            assertThat(AppVersion.parse(name)).isNull()
            assertThat(isNewer(current = "2.45.1", latest = name)).isFalse()
            assertThat(isNewer(current = name, latest = "2.46.0")).isFalse()
        }
    }
}
