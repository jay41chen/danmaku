package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestMode
import org.junit.Test

class ViewModelSingleEntryDetectorTest {
    private fun run(source: String, vararg skip: TestMode) =
        check(ViewModelSingleEntryDetector.ISSUE, viewModelStub, kotlin(source).indented(), skip = arrayOf(*skip))

    @Test
    fun onIntentPropertiesOverridesAndFactoryAreClean() {
        run(
            """
            package app.ui

            import androidx.lifecycle.ViewModel

            class HomeViewModel : ViewModel() {
                val uiState: String = ""
                fun onIntent(intent: Int) = load()
                private fun load() {}
                internal fun forTest() {}
                override fun onCleared() {}
                override fun toString() = ""

                interface Factory {
                    fun create(id: String): HomeViewModel
                }
            }
            """,
        ).expectClean()
    }

    @Test
    fun extraPublicMethodIsFlagged() {
        run(
            """
            package app.ui

            import androidx.lifecycle.ViewModel

            open class BaseViewModel : ViewModel()

            class HomeViewModel : BaseViewModel() {
                fun onIntent(intent: Int) {}
                fun logout() {}
            }
            """,
        ).expectErrorCount(1).expectContains("把 logout 改成一種 intent")
    }

    @Test
    fun overrideOfOwnInterfaceIsFlagged() {
        run(
            """
            package app.ui

            import androidx.lifecycle.ViewModel

            interface Retryable {
                fun retry()
            }

            class HomeViewModel : ViewModel(), Retryable {
                override fun retry() {}
            }
            """,
        ).expectErrorCount(1)
    }

    @Test
    fun overrideOfProtectedMethodIsClean() {
        run(
            """
            package app.ui

            import androidx.lifecycle.ViewModel

            abstract class BaseViewModel : ViewModel() {
                protected abstract fun hook()
            }

            class HomeViewModel : BaseViewModel() {
                fun onIntent(intent: Int) {}
                override fun hook() {}
                fun logout() {}
            }
            """,
            // 這個模式只在父類別的 hook 加預設參數，子類別就不再是 override
            TestMode.JVM_OVERLOADS,
        ).expectErrorCount(1).expectContains("把 logout 改成一種 intent")
    }

    @Test
    fun suppressedQueryIsClean() {
        run(
            """
            package app.ui

            import androidx.lifecycle.ViewModel

            class RoomViewModel : ViewModel() {
                @Suppress("ViewModelSingleEntry") // 只查詢
                fun nowMillis(): Long = 0
            }
            """,
        ).expectClean()
    }

    @Test
    fun otherClassIsIgnored() {
        run("package app.ui\nclass Presenter { fun go() {} }").expectClean()
    }
}
