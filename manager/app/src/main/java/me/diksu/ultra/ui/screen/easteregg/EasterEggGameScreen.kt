package me.diksu.ultra.ui.screen.easteregg

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.diksu.ultra.R
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.navigation3.LocalNavigator
import kotlin.math.hypot
import kotlin.random.Random

/**
 * 关于页的隐藏小游戏彩蛋。
 *
 * 点漂浮的光点加分，没有时间限制、没有失败条件、也没有终点；光点会一直刷新，
 * 分数没有上限。退出只通过返回键/顶栏，游戏本身永远不会结束。
 */
private data class GlowStar(
    val x: Float,
    val y: Float,
    val vx: Float,
    val vy: Float,
    val radius: Float,
    val color: Color,
)

private val starColors = listOf(
    Color(0xFF8AB4FF),
    Color(0xFFB69CFF),
    Color(0xFFFFD166),
    Color(0xFF7EF0C8),
    Color(0xFFFF9BC4),
)

private fun newStar(random: Random = Random.Default): GlowStar = GlowStar(
    x = 0.12f + random.nextFloat() * 0.76f,
    y = 0.14f + random.nextFloat() * 0.72f,
    vx = (random.nextFloat() - 0.5f) * 0.045f,
    vy = (random.nextFloat() - 0.5f) * 0.045f,
    radius = 9f + random.nextFloat() * 10f,
    color = starColors[random.nextInt(starColors.size)],
)

@Composable
fun EasterEggGameScreen() {
    val navigator = LocalNavigator.current
    var score by rememberSaveable { mutableIntStateOf(0) }
    var stars by remember { mutableStateOf(List(9) { newStar() }) }
    val latestStars by rememberUpdatedState(stars)

    LaunchedEffect(Unit) {
        var lastFrame = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastFrame != 0L) {
                    val dt = ((now - lastFrame) / 1_000_000_000f).coerceAtMost(0.05f)
                    stars = stars.map { star ->
                        var nx = star.x + star.vx * dt
                        var ny = star.y + star.vy * dt
                        var nvx = star.vx
                        var nvy = star.vy
                        if (nx < 0.06f || nx > 0.94f) {
                            nvx = -nvx
                            nx = nx.coerceIn(0.06f, 0.94f)
                        }
                        if (ny < 0.08f || ny > 0.92f) {
                            nvy = -nvy
                            ny = ny.coerceIn(0.08f, 0.92f)
                        }
                        star.copy(x = nx, y = ny, vx = nvx, vy = nvy)
                    }
                }
                lastFrame = now
            }
        }
    }

    FeatureScaffold(
        title = stringResource(R.string.easter_egg_title),
        onBack = { navigator.pop() },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            val w = size.width.toFloat()
                            val h = size.height.toFloat()
                            if (w <= 0f || h <= 0f) return@detectTapGestures
                            val hitIndex = latestStars.indexOfFirst { star ->
                                val dx = offset.x - star.x * w
                                val dy = offset.y - star.y * h
                                val hitRadius = (star.radius * 2.6f).coerceAtLeast(42f)
                                hypot(dx, dy) <= hitRadius
                            }
                            if (hitIndex >= 0) {
                                score += 1
                                val replacement = newStar()
                                stars = latestStars.toMutableList().also { it[hitIndex] = replacement }
                            }
                        }
                    }
            ) {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0xFF1A2340), Color(0xFF0B1020), Color(0xFF05070E)),
                        center = Offset(size.width * 0.5f, size.height * 0.42f),
                        radius = size.maxDimension * 0.85f,
                    )
                )
                // 细碎背景星尘，让画面不是一块纯色。
                val dust = 48
                for (i in 0 until dust) {
                    val x = ((i * 73) % 100) / 100f * size.width
                    val y = ((i * 37) % 100) / 100f * size.height
                    drawCircle(
                        color = Color.White.copy(alpha = 0.08f + (i % 3) * 0.04f),
                        radius = (1.2f + (i % 4) * 0.6f) * density,
                        center = Offset(x, y),
                    )
                }
                stars.forEach { star ->
                    val center = Offset(star.x * size.width, star.y * size.height)
                    val r = star.radius * density
                    drawCircle(star.color.copy(alpha = 0.10f), radius = r * 2.8f, center = center)
                    drawCircle(star.color.copy(alpha = 0.22f), radius = r * 1.8f, center = center)
                    drawCircle(star.color.copy(alpha = 0.92f), radius = r, center = center)
                    drawCircle(Color.White.copy(alpha = 0.92f), radius = r * 0.34f, center = center)
                }
            }

            Text(
                text = stringResource(R.string.easter_egg_score, score),
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 18.dp)
                    .background(Color.Black.copy(alpha = 0.35f), RoundedCornerShape(50))
                    .padding(horizontal = 18.dp, vertical = 8.dp),
            )

            Text(
                text = stringResource(R.string.easter_egg_hint),
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 22.dp),
            )
        }
    }
}
