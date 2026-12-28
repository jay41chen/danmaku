package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import org.junit.Test

class SerializableVisibilityDetectorTest {
    private fun run(source: String) =
        check(SerializableVisibilityDetector.ISSUE, serializableStub, kotlin(source).indented())

    @Test
    fun publicClassesAreFlaggedIncludingNested() {
        run(
            """
            package app.data.remote.dto

            import kotlinx.serialization.Serializable

            @Serializable
            data class UserDto(val id: Long)

            class Frames {
                @Serializable
                data class Join(val room: String)
            }
            """,
        ).expectErrorCount(2).expectContains("把 UserDto 標成").expectContains("把 Join 標成")
    }

    @Test
    fun internalPrivateAndHiddenByOuterAreClean() {
        run(
            """
            package app.data

            import kotlinx.serialization.Serializable

            @Serializable
            internal data class A(val id: Long)

            @Serializable
            private data class B(val id: Long)

            internal class Outer {
                @Serializable
                data class C(val id: Long)

                class Middle {
                    @Serializable
                    data class D(val id: Long)
                }
            }

            private object Holder {
                @Serializable
                data class E(val id: Long)
            }

            class NotSerializable
            """,
        ).expectClean()
    }

    @Test
    fun otherPackagesAreIgnored() {
        run(
            """
            package app.ui.navigation

            import kotlinx.serialization.Serializable

            @Serializable
            data class RoomKey(val id: String)
            """,
        ).expectClean()
    }
}
