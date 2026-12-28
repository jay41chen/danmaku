package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import org.junit.Test

class UseCaseScopeFunctionDetectorTest {
    private val useCase = kotlin(
        """
        package app.domain.usecase

        class LoginUseCase {
            fun execute() {}
        }
        """,
    ).indented()

    private fun run(source: String) =
        check(UseCaseScopeFunctionDetector.ISSUE, useCase, kotlin(source).indented())

    @Test
    fun runAndSafeCallRunAreFlagged() {
        run(
            """
            package app.ui

            import app.domain.usecase.LoginUseCase

            fun screen(useCase: LoginUseCase, maybe: LoginUseCase?) {
                useCase.run { }
                maybe?.run { }
            }
            """,
        ).expectErrorCount(2).expectContains("不會執行 LoginUseCase")
    }

    @Test
    fun otherScopeFunctionsAndOtherReceiversAreClean() {
        run(
            """
            package app.ui

            import app.domain.usecase.LoginUseCase

            fun screen(useCase: LoginUseCase) {
                useCase.execute()
                useCase.let { it.execute() }
                useCase.apply { execute() }
                useCase.also { it.execute() }
                "text".run { length }
                run { useCase.execute() }
            }
            """,
        ).expectClean()
    }

    @Test
    fun ownFunctionNamedRunIsClean() {
        run(
            """
            package app.ui

            import app.domain.usecase.LoginUseCase

            fun LoginUseCase.run(times: Int) {}

            fun screen(useCase: LoginUseCase) {
                useCase.run(2)
                fun run(block: () -> Unit) {}
                run { useCase.execute() }
            }
            """,
        ).expectClean()
    }
}
