package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestMode
import org.junit.Test

class UseCaseExecuteDetectorTest {
    private fun run(source: String, vararg skip: TestMode) =
        check(UseCaseExecuteDetector.ISSUE, kotlin(source).indented(), skip = arrayOf(*skip))

    @Test
    fun singleExecuteWithPrivateAndInternalHelpersIsClean() {
        run(
            """
            package app.domain.usecase

            class LoginUseCase(val name: String) {
                constructor() : this("")
                suspend fun execute() = helper()
                private fun helper() {}
                internal fun visibleForModule() {}
                protected fun forSubclass() {}
            }
            """,
        ).expectClean()
    }

    @Test
    fun otherNameIsFlagged() {
        run(
            """
            package app.domain.usecase

            class LoginUseCase {
                fun login() {}
            }
            """,
        ).expectErrorCount(2).expectContains("把 login 改成 private").expectContains("缺少公開的 execute")
    }

    @Test
    fun secondMethodAndOverloadAreFlagged() {
        run(
            """
            package app.domain.usecase

            class LoginUseCase {
                fun execute() {}
                fun execute(id: Long) {}
                operator fun invoke() {}
            }
            """,
        ).expectErrorCount(2).expectContains("把 execute 改成 private").expectContains("把 invoke 改成 private")
    }

    @Test
    fun overrideOfProtectedMethodIsClean() {
        run(
            """
            package app.domain.usecase

            abstract class Base {
                protected abstract fun hook()
            }

            class LoginUseCase : Base() {
                fun execute() {}
                override fun hook() {}
                fun logout() {}
            }
            """,
            // 這個模式只在父類別的 hook 加預設參數，子類別就不再是 override
            TestMode.JVM_OVERLOADS,
        ).expectErrorCount(1).expectContains("把 logout 改成 private")
    }

    @Test
    fun otherPackageAndOtherSuffixAreIgnored() {
        check(
            UseCaseExecuteDetector.ISSUE,
            kotlin("package app.ui\nclass FakeUseCase { fun go() {} }"),
            kotlin("package app.domain.usecase\nclass Helper { fun go() {} }"),
        ).expectClean()
    }
}
