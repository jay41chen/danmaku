package io.github.jay41chen.danmaku.lint

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API

// lint 從 META-INF/services 找到這個類別；新規則要加進 issues 才會生效
class DanmakuIssueRegistry : IssueRegistry() {
    override val issues = listOf(
        UseCaseExecuteDetector.ISSUE,
        UseCaseScopeFunctionDetector.ISSUE,
        ViewModelSingleEntryDetector.ISSUE,
        SerializableVisibilityDetector.ISSUE,
    )

    override val api = CURRENT_API

    override val vendor = Vendor(vendorName = "danmaku")
}
