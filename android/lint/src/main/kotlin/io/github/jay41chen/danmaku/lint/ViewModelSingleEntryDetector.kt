package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UMethod

/**
 * 抓：ViewModel 除了 onIntent 以外的公開方法。
 * 壞：class HomeViewModel : ViewModel() { fun logout() {} }
 * 好：class HomeViewModel : ViewModel() { fun onIntent(intent: HomeIntent) {} }
 *
 * 只回傳值、不改狀態的查詢可以加 @Suppress("ViewModelSingleEntry")，並寫上原因。
 */
class ViewModelSingleEntryDetector : Detector(), SourceCodeScanner {
    override fun getApplicableUastTypes() = listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext) = object : UElementHandler() {
        override fun visitClass(node: UClass) {
            if (!context.evaluator.extendsClass(node, "androidx.lifecycle.ViewModel", true)) return

            node.declaredFunctions()
                .filter { it.isKotlinPublic() }
                .filterNot { it.name == "onIntent" || overridesFrameworkMethod(it) }
                .forEach { method ->
                    context.report(
                        ISSUE, method, context.getNameLocation(method),
                        "ViewModel 的公開入口只有 `onIntent`：把 `${method.name}` 改成一種 intent，或改成 private",
                    )
                }
        }
    }

    // 自己介面的 override 不放行，否則包一層介面就能繞過規則
    private fun overridesFrameworkMethod(method: UMethod): Boolean =
        method.has(KtTokens.OVERRIDE_KEYWORD) && method.javaPsi.findSuperMethods().any { superMethod ->
            val owner = superMethod.containingClass?.qualifiedName.orEmpty()
            frameworkPackages.any(owner::startsWith)
        }

    companion object {
        private val frameworkPackages = listOf("android.", "androidx.", "java.", "kotlin.")

        val ISSUE = errorIssue(
            id = "ViewModelSingleEntry",
            description = "ViewModel 只能從 onIntent 進入",
            explanation = "畫面的每個動作都是一個 intent，從 `onIntent` 進來，狀態的改變才只有一個起點。",
            detector = ViewModelSingleEntryDetector::class.java,
        )
    }
}
