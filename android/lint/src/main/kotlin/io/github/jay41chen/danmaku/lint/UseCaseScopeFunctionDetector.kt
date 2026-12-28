package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import org.jetbrains.uast.UCallExpression

/**
 * 抓：對 UseCase 呼叫 Kotlin 內建的 run。它編譯得過，但只是執行 lambda，沒有呼叫 UseCase。
 * 壞：loginUseCase.run { }
 * 好：loginUseCase.execute(username, password)
 */
class UseCaseScopeFunctionDetector : Detector(), SourceCodeScanner {
    override fun getApplicableMethodNames() = listOf("run")

    override fun visitMethodCall(context: JavaContext, node: UCallExpression, method: PsiMethod) {
        // 自己定義的 run 不算，只看 stdlib 的那一個
        if (method.containingClass?.qualifiedName?.startsWith("kotlin.StandardKt") != true) return
        val receiver = (node.receiverType as? PsiClassType)?.resolve() ?: return
        val packageName = receiver.qualifiedName?.substringBeforeLast('.', "") ?: return
        if (!isUseCase(receiver.name, packageName)) return

        context.report(
            ISSUE, node, context.getLocation(node),
            "`run` 是 Kotlin 的 scope function，不會執行 ${receiver.name}：改呼叫 `execute(...)`",
        )
    }

    companion object {
        val ISSUE = errorIssue(
            id = "UseCaseScopeFunction",
            description = "不要對 UseCase 呼叫 run",
            explanation = "`useCase.run { }` 看起來像在執行 UseCase，實際上 `execute` 完全沒被呼叫。",
            detector = UseCaseScopeFunctionDetector::class.java,
        )
    }
}
