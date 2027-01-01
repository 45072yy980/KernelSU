package me.diksu.ultra.ui.screen.easteregg

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.diksu.ultra.R
import me.diksu.ultra.ui.component.FeatureActionButton
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.navigation3.LocalNavigator
import kotlin.math.abs
import kotlin.random.Random

/**
 * 关于页的隐藏彩蛋：2048 无尽版。
 *
 * 规则和普通 2048 一样滑动合并，但棋盘填满且无路可走时不会结束：
 * 自动清掉最小的数字腾出空间，分数和最大数字保留，可以一直玩下去。
 */
private const val BOARD_SIZE = 4
private const val CELL_COUNT = BOARD_SIZE * BOARD_SIZE

private fun emptyBoard(): List<Long> = List(CELL_COUNT) { 0L }

private fun spawnTile(board: List<Long>): List<Long> {
    val empty = board.indices.filter { board[it] == 0L }
    if (empty.isEmpty()) return board
    val index = empty[Random.nextInt(empty.size)]
    val value = if (Random.nextInt(10) == 0) 4L else 2L
    return board.toMutableList().also { it[index] = value }
}

private fun collapseLine(line: List<Long>): Pair<List<Long>, Long> {
    val out = ArrayList<Long>(BOARD_SIZE)
    var gained = 0L
    var i = 0
    while (i < line.size) {
        val value = line[i]
        if (value == 0L) {
            i++
            continue
        }
        if (i + 1 < line.size && line[i + 1] == value) {
            val merged = value * 2
            out.add(merged)
            gained += merged
            i += 2
        } else {
            out.add(value)
            i++
        }
    }
    while (out.size < BOARD_SIZE) out.add(0L)
    return out to gained
}

/** 0=left, 1=right, 2=up, 3=down. */
private fun moveBoard(board: List<Long>, direction: Int): Pair<List<Long>, Long> {
    val next = MutableList(CELL_COUNT) { 0L }
    var gained = 0L
    for (line in 0 until BOARD_SIZE) {
        val indices = when (direction) {
            0 -> (0 until BOARD_SIZE).map { line * BOARD_SIZE + it }
            1 -> (0 until BOARD_SIZE).reversed().map { line * BOARD_SIZE + it }
            2 -> (0 until BOARD_SIZE).map { it * BOARD_SIZE + line }
            else -> (0 until BOARD_SIZE).reversed().map { it * BOARD_SIZE + line }
        }
        val values = indices.map { board[it] }
        val (collapsed, lineGain) = collapseLine(values)
        gained += lineGain
        indices.forEachIndexed { pos, index -> next[index] = collapsed[pos] }
    }
    return next to gained
}

private fun hasMoves(board: List<Long>): Boolean {
    if (board.any { it == 0L }) return true
    for (r in 0 until BOARD_SIZE) {
        for (c in 0 until BOARD_SIZE) {
            val value = board[r * BOARD_SIZE + c]
            if (c + 1 < BOARD_SIZE && board[r * BOARD_SIZE + c + 1] == value) return true
            if (r + 1 < BOARD_SIZE && board[(r + 1) * BOARD_SIZE + c] == value) return true
        }
    }
    return false
}

private fun tileColor(value: Long): Color = when (value) {
    2L -> Color(0xFFEEE4DA)
    4L -> Color(0xFFEDE0C8)
    8L -> Color(0xFFF2B179)
    16L -> Color(0xFFF59563)
    32L -> Color(0xFFF67C5F)
    64L -> Color(0xFFF65E3B)
    128L -> Color(0xFFEDCF72)
    256L -> Color(0xFFEDCC61)
    512L -> Color(0xFFEDC850)
    1024L -> Color(0xFFEDC53F)
    2048L -> Color(0xFFEDC22E)
    else -> Color(0xFF3C3A32)
}

private fun tileTextColor(value: Long): Color =
    if (value <= 4L) Color(0xFF776E65) else Color.White

@Composable
fun EasterEggGameScreen() {
    val navigator = LocalNavigator.current
    val clearNotice = stringResource(R.string.easter_egg_clear)
    var board by remember { mutableStateOf(spawnTile(spawnTile(emptyBoard()))) }
    var score by rememberSaveable { mutableLongStateOf(0L) }
    var best by rememberSaveable { mutableLongStateOf(0L) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun applyMove(direction: Int) {
        val (moved, gained) = moveBoard(board, direction)
        if (moved == board) return
        var next = spawnTile(moved)
        score += gained
        if (score > best) best = score
        var cleared = false
        var guard = 0
        while (!hasMoves(next) && guard < 8) {
            val minValue = next.filter { it > 0L }.minOrNull() ?: break
            next = next.map { if (it == minValue) 0L else it }
            next = spawnTile(next)
            cleared = true
            guard++
        }
        board = next
        notice = if (cleared) clearNotice else null
    }

    fun resetGame() {
        board = spawnTile(spawnTile(emptyBoard()))
        score = 0L
        notice = null
    }

    FeatureScaffold(
        title = stringResource(R.string.easter_egg_title),
        onBack = { navigator.pop() },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ScoreCard(
                    label = stringResource(R.string.easter_egg_score_label),
                    value = score,
                    modifier = Modifier.weight(1f),
                )
                ScoreCard(
                    label = stringResource(R.string.easter_egg_best),
                    value = best,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFFBBADA0))
                    .pointerInput(Unit) {
                        var drag = Offset.Zero
                        val threshold = 24.dp.toPx()
                        detectDragGestures(
                            onDragStart = { drag = Offset.Zero },
                            onDrag = { change, amount ->
                                drag += amount
                                change.consume()
                            },
                            onDragEnd = {
                                if (abs(drag.x) >= threshold || abs(drag.y) >= threshold) {
                                    val direction = if (abs(drag.x) > abs(drag.y)) {
                                        if (drag.x > 0f) 1 else 0
                                    } else {
                                        if (drag.y > 0f) 3 else 2
                                    }
                                    applyMove(direction)
                                }
                                drag = Offset.Zero
                            },
                            onDragCancel = { drag = Offset.Zero },
                        )
                    },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (row in 0 until BOARD_SIZE) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (col in 0 until BOARD_SIZE) {
                                val value = board[row * BOARD_SIZE + col]
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (value == 0L) Color(0xFFCDC1B4) else tileColor(value)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (value != 0L) {
                                        Text(
                                            text = value.toString(),
                                            color = tileTextColor(value),
                                            fontSize = when {
                                                value < 100L -> 28.sp
                                                value < 1000L -> 22.sp
                                                value < 10000L -> 18.sp
                                                else -> 14.sp
                                            },
                                            fontWeight = FontWeight.Bold,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            FeatureText(
                text = stringResource(R.string.easter_egg_hint),
                muted = true,
                size = 13,
                modifier = Modifier.fillMaxWidth(),
            )
            notice?.let {
                Spacer(Modifier.height(6.dp))
                FeatureText(
                    text = it,
                    muted = true,
                    size = 13,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(14.dp))
            FeatureActionButton(
                text = stringResource(R.string.easter_egg_restart),
                onClick = { resetGame() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ScoreCard(label: String, value: Long, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFFBBADA0))
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            color = Color(0xFFEEE4DA),
            fontSize = 12.sp,
        )
        Text(
            text = value.toString(),
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}
