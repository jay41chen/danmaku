package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.checks.infrastructure.TestFile
import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestLintResult
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import com.android.tools.lint.checks.infrastructure.TestMode
import com.android.tools.lint.detector.api.Issue

internal fun check(issue: Issue, vararg files: TestFile, skip: Array<TestMode> = emptyArray()): TestLintResult =
    lint().files(*files).issues(issue).allowMissingSdk().skipTestModes(*skip).run()

// 測試環境沒有真的函式庫，用同名的假類別代替
internal val viewModelStub = kotlin(
    """
    package androidx.lifecycle

    abstract class ViewModel {
        protected open fun onCleared() {}
    }
    """,
).indented()

internal val serializableStub = kotlin(
    """
    package kotlinx.serialization

    annotation class Serializable
    """,
).indented()
