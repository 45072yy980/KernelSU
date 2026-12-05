package me.diksu.ultra.ui.screen.envcheck

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.data.envcheck.EnvCheckItem
import me.diksu.ultra.data.envcheck.EnvCheckRepository
import me.diksu.ultra.data.envcheck.EnvCheckResult
import me.diksu.ultra.ui.component.FeatureActionButton
import me.diksu.ultra.ui.component.FeatureCard
import me.diksu.ultra.ui.component.FeatureMessage
import me.diksu.ultra.ui.component.FeatureProgress
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.component.FeatureSectionTitle
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.navigation3.LocalNavigator

/**
 * 环境检测。
 *
 * 这里要回答的问题不是「root 能不能看到 root 痕迹」—— 当然能。真正要回答
 * 的是「检测方能看到什么」，所以探针是在降权到普通应用 UID 之后跑的。
 *
 * 结果分三态展示，而且**未验证绝不能被说成安全**：域切换失败、降权失败、
 * 某项探测自己出错，都归到「未验证」，并在页面上明确统计出来。
 */
@Composable
fun EnvCheckScreen() {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val repository = remember { EnvCheckRepository() }

    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<EnvCheckResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun runCheck() {
        if (running) return
        scope.launch {
            running = true
            error = null
            val outcome = withContext(Dispatchers.IO) { repository.run() }
            outcome.fold(
                onSuccess = { result = it },
                onFailure = {
                    result = null
                    error = it.message ?: it::class.java.simpleName
                },
            )
            running = false
        }
    }

    FeatureScaffold(
        title = "环境检测",
        onBack = { navigator.pop() },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(horizontal = 12.dp),
            contentPadding = padding,
        ) {
            item {
                FeatureCard {
                    FeatureText(
                        text = "以未授权应用的视角，检查 root 痕迹实际暴露成什么样。" +
                            "探针会先降权到普通应用 UID 再跑 —— 用 root 身份去扫是没有意义的。",
                        size = 13,
                        muted = true,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            item {
                FeatureCard {
                    FeatureActionButton(
                        text = if (running) "检测中…" else if (result == null) "开始检测" else "重新检测",
                        enabled = !running,
                        onClick = { runCheck() },
                    )
                }
                FeatureProgress(visible = running)
            }

            error?.let { message ->
                item {
                    FeatureMessage(text = message, error = true)
                }
            }

            result?.let { checked ->
                item {
                    FeatureSectionTitle("结论")
                    FeatureCard {
                        FeatureText(
                            text = verdictText(checked),
                            size = 15,
                            modifier = Modifier.padding(16.dp),
                        )
                        FeatureText(
                            text = "探针 UID ${checked.uid} · ${checked.context}",
                            size = 11,
                            muted = true,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }

                item {
                    FeatureSectionTitle("各项结果")
                    FeatureCard {
                        checked.items.forEach { item ->
                            EnvCheckRow(item)
                        }
                    }
                }

                item {
                    FeatureCard {
                        FeatureText(
                            text = "只覆盖本地静态痕迹，不保证通过 Play Integrity 或服务端风控。" +
                                "「未验证」表示探针没能拿到可信结论，不等于安全。",
                            size = 12,
                            muted = true,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** 单条结果：三态用文字说清楚，不靠颜色暗示。 */
@Composable
private fun EnvCheckRow(item: EnvCheckItem) {
    val status = when (item.exposed) {
        true -> "已暴露"
        false -> "干净"
        null -> "未验证"
    }
    FeatureCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth()) {
                FeatureText(
                    text = item.label,
                    size = 14,
                    modifier = Modifier.weight(1f),
                )
                FeatureText(
                    text = status,
                    size = 13,
                    // 颜色交给主题：三态的区别已经由文字表达，颜色只是辅助。
                    color = when (item.exposed) {
                        true -> AccentBad
                        false -> AccentGood
                        null -> null
                    },
                )
            }
            if (item.detail.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = item.detail,
                    size = 11,
                    muted = true,
                )
            }
        }
    }
}

/** 与设置页那套告警色保持一致。 */
private val AccentBad = Color(0xFFE53935)
private val AccentGood = Color(0xFF2FA84F)

/**
 * 一句话结论。
 *
 * 三种情况必须分开说，绝不能把「未验证」混进「干净」：
 * - 有暴露 → 明确列出数量
 * - 全未验证 / 部分未验证 → 说清楚未验证几项
 * - 全部验证且都干净 → 才可以说干净
 */
private fun verdictText(result: EnvCheckResult): String {
    if (result.selinuxLimited) {
        return "未能切到未授权应用的 SELinux 域，本次结果全部不可信（未验证）"
    }
    if (result.items.isEmpty()) return "没有拿到任何探测结果"
    val exposed = result.items.count { it.exposed == true }
    val unverified = result.items.count { !it.verified }
    val clean = result.items.count { it.exposed == false }
    return buildString {
        append("共 ${result.items.size} 项：")
        append("已暴露 $exposed、干净 $clean")
        if (unverified > 0) append("、未验证 $unverified")
        when {
            exposed > 0 -> append("。检测方能看到 root 痕迹。")
            unverified > 0 -> append("。有未验证项，不能据此认为安全。")
            else -> append("。当前未发现暴露面。")
        }
    }
}
