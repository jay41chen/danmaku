package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UClass

/**
 * 抓：domain.usecase 裡的 XxxUseCase 沒有「剛好一個、叫 execute」的公開方法。
 * 壞：class LoginUseCase { fun login() {} }
 * 好：class LoginUseCase { fun execute() {} }
 */
class UseCaseExecuteDetector : Detector(), SourceCodeScanner {
    override fun getApplicableUastTypes() = listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext) = object : UElementHandler() {
        override fun visitClass(node: UClass) {
            val packageName = context.uastFile?.packageName ?: return
            if (!isUseCase(node.name, packageName)) return

            val publicMethods = node.declaredFunctions().filter { it.isKotlinPublic() }
            val (executes, others) = publicMethods.partition { it.name == "execute" }

            (others + executes.drop(1)).forEach { method ->
                context.report(
                    ISSUE, method, context.getNameLocation(method),
                    "UseCase 只能有一個公開方法 `execute`：把 `${method.name}` 改成 private，或拆成另一個 UseCase",
                )
            }
            if (executes.isEmpty()) {
                context.report(
                    ISSUE, node, context.getNameLocation(node),
                    "UseCase 缺少公開的 `execute`：把對外的方法命名為 `execute`",
                )
            }
        }
    }

    companion object {
        val ISSUE = errorIssue(
            id = "UseCaseExecute",
            description = "UseCase 只能有一個公開方法 execute",
            explanation = "一個 UseCase 代表一個動作，呼叫端一律寫 `useCase.execute(...)`。",
            detector = UseCaseExecuteDetector::class.java,
        )
    }
}
