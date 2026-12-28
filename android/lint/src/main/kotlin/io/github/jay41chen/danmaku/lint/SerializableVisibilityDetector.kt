package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.uast.UClass
import org.jetbrains.uast.getContainingUClass

/**
 * 抓：data 套件裡公開的 @Serializable 類別（JSON 格式不該外流到其他 module）。
 * 壞：@Serializable data class UserDto(val id: Long)
 * 好：@Serializable internal data class UserDto(val id: Long)
 */
class SerializableVisibilityDetector : Detector(), SourceCodeScanner {
    override fun getApplicableUastTypes() = listOf(UClass::class.java)

    override fun createUastHandler(context: JavaContext) = object : UElementHandler() {
        override fun visitClass(node: UClass) {
            val packageName = context.uastFile?.packageName ?: return
            if (!dataPackage.containsMatchIn(packageName)) return
            if (node.uAnnotations.none { it.qualifiedName == "kotlinx.serialization.Serializable" }) return

            // 外層任何一層是 private / internal，裡面的類別外面就看不到
            val hidden = generateSequence(node) { it.getContainingUClass() }
                .any { it.has(KtTokens.PRIVATE_KEYWORD) || it.has(KtTokens.INTERNAL_KEYWORD) }
            if (hidden) return

            context.report(
                ISSUE, node, context.getNameLocation(node),
                "data 層的 @Serializable 類別不能公開：把 `${node.name}` 標成 `internal` 或 `private`",
            )
        }
    }

    companion object {
        private val dataPackage = Regex("""(^|\.)data(\.|$)""")

        val ISSUE = errorIssue(
            id = "SerializableVisibility",
            description = "data 層的 @Serializable 類別要是 internal 或 private",
            explanation = "它們是網路和存檔的格式，其他 module 應該只看到 domain 的 model。",
            detector = SerializableVisibilityDetector::class.java,
        )
    }
}
