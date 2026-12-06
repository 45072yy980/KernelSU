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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.R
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
    // verdictText 是普通函数，不能用 stringResource，所以这里取 Context 传进去。
    val context = LocalContext.current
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
        title = stringResource(R.string.envcheck_title),
        onBack = { navigator.pop() },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(horizontal = 12.dp),
            contentPadding = padding,
        ) {
            item {
                FeatureCard {
                    FeatureText(
                        text = stringResource(R.string.ec_intro),
                        size = 13,
                        muted = true,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            item {
                FeatureCard {
                    FeatureActionButton(
                        text = when {
                running -> stringResource(R.string.ec_running)
                result == null -> stringResource(R.string.ec_start)
                else -> stringResource(R.string.ec_restart)
            },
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
                    FeatureSectionTitle(stringResource(R.string.ec_conclusion))
                    FeatureCard {
                        FeatureText(
                            text = verdictText(context, checked),
                            size = 15,
                            modifier = Modifier.padding(16.dp),
                        )
                        FeatureText(
                            text = stringResource(R.string.ec_probe_uid, checked.uid, checked.context),
                            size = 11,
                            muted = true,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }

                item {
                    FeatureSectionTitle(stringResource(R.string.ec_items))
                    FeatureCard {
                        checked.items.forEach { item ->
                            EnvCheckRow(item)
                        }
                    }
                }

                item {
                    FeatureCard {
                        FeatureText(
                            text = stringResource(R.string.ec_disclaimer),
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
        true -> stringResource(R.string.ec_exposed)
        false -> stringResource(R.string.ec_clean)
        null -> stringResource(R.string.ec_unverified)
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
private fun verdictText(context: android.content.Context, result: EnvCheckResult): String {
    if (result.selinuxLimited) {
        return context.getString(R.string.ec_no_selinux_domain)
    }
    if (result.items.isEmpty()) return context.getString(R.string.ec_no_results)
    val exposed = result.items.count { it.exposed == true }
    val unverified = result.items.count { !it.verified }
    val clean = result.items.count { it.exposed == false }
    return buildString {
        append(context.getString(R.string.ec_summary_count, result.items.size))
        append(context.getString(R.string.ec_summary_detail, exposed, clean))
        if (unverified > 0) append(context.getString(R.string.ec_summary_unverified, unverified))
        when {
            exposed > 0 -> append(context.getString(R.string.ec_summary_exposed_tail))
            unverified > 0 -> append(context.getString(R.string.ec_summary_unverified_tail))
            else -> append(context.getString(R.string.ec_summary_clean_tail))
        }
    }
}
