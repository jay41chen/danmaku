package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.intellij.psi.PsiModifier
import org.jetbrains.kotlin.lexer.KtModifierKeywordToken
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UDeclaration
import org.jetbrains.uast.UMethod

// 看 Kotlin 原始碼上的修飾詞：internal 在 JVM 層是 public，只看編譯結果會判斷錯
internal fun UDeclaration.has(modifier: KtModifierKeywordToken): Boolean =
    (sourcePsi as? KtModifierListOwner)?.hasModifier(modifier) == true

internal fun UDeclaration.isKotlinPublic(): Boolean =
    !has(KtTokens.PRIVATE_KEYWORD) && !has(KtTokens.INTERNAL_KEYWORD) && !has(KtTokens.PROTECTED_KEYWORD) &&
        // override protected 方法時通常不重寫 protected，要看解析後的可見性
        (this as? UMethod)?.hasModifierProperty(PsiModifier.PROTECTED) != true

// 原始碼裡寫出來的 fun（建構子、屬性 getter、data class 產生的方法都不是）
// @JvmOverloads 會讓同一個 fun 出現很多次，用原始碼位置去重
internal fun UClass.declaredFunctions(): List<UMethod> =
    methods.filter { it.sourcePsi is KtNamedFunction }.distinctBy { it.sourcePsi }

private val useCasePackage = Regex("""(^|\.)domain\.usecase(\.|$)""")

internal fun isUseCase(className: String?, packageName: String): Boolean =
    className?.endsWith("UseCase") == true && useCasePackage.containsMatchIn(packageName)

internal fun errorIssue(
    id: String,
    description: String,
    explanation: String,
    detector: Class<out Detector>,
): Issue = Issue.create(
    id = id,
    briefDescription = description,
    explanation = explanation,
    category = Category.CORRECTNESS,
    severity = Severity.ERROR,
    // JAVA_FILE 也包含 Kotlin；沒有列 TEST_SOURCES，所以不檢查測試
    implementation = Implementation(detector, Scope.JAVA_FILE_SCOPE),
)
