package me.diksu.ultra.ui.component.miuix

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurBlendMode
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.BackdropEffectScope
import top.yukonga.miuix.kmp.blur.BackdropPipeline
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.textureBlurEffect
import top.yukonga.miuix.kmp.material.EdgeLightSource
import top.yukonga.miuix.kmp.material.EdgePeak
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.drawEdgeStroke
import me.diksu.ultra.ui.component.liquid.lens
import me.diksu.ultra.ui.util.LocalWallpaperBackdrop

/**
 * 柔光玻璃的模糊半径。
 *
 * 22 让背景保留一点轮廓但细节化开，比原来的 46 更像能透出壁纸的玻璃，不会糊成一整片
 * 实心色。
 */
private const val SoftLightBlurRadius = 22f

/**
 * 柔光层压在模糊结果上的那一点提亮。柔光混合模式下白色只把下面的颜色提亮、不改色相，
 * 所以卡片得到的是「背景自己的颜色更亮一点」，而不是被刷上一层别的颜色。
 *
 * 刻意压得很低：卡片上的文字是按「卡片比图片暗」配的（见 HomeMiuix 的 statusTitleColor），
 * 这层提亮一多，亮字就失去对比度了。
 */
private const val SoftLightTint = 0.10f

/**
 * 模糊结果的饱和度。柔光玻璃靠颜色活着：背景化开后仍是一片有颜色的光，而不是一团灰。
 * 饱和度不改亮度，所以这一项是白拿的。
 */
private const val SoftLightSaturation = 1.2f

/**
 * 压在模糊结果上的暗色。卡片必须比它身后的图片暗一档，上面的亮字才有东西可站；
 * 把背景暗度滑到 0 时尤其如此，否则卡片会和壁纸同亮度，只剩文字浮着。
 */
private const val CardTint = 0.10f

/**
 * 上亮下暗的高光：玻璃的厚度感来自这里——上沿一道亮边、下沿收暗，卡片才「浮」在页面上。
 * 这层不模糊，是画在柔光之上的纯色渐变。上沿也压得很低，原因同 [SoftLightTint]：
 * 状态卡的标题就在卡片最上面。
 */
private const val SheenTop = 0.12f
private const val SheenBottom = 0.06f

/**
 * 垫在模糊层下面的暗底：模糊结果如果存在半透明区域（边缘、变换过程中），透出来的是这层
 * 暗色，而不是卡片背后那块更亮的壁纸。
 */
private const val ScrimAlpha = 0.10f

/** 边缘折射带的高度与偏移量（dp）：只影响卡片轮廓内侧一圈，让边缘像玻璃一样弯折背景。 */
private const val LensRefractionHeightDp = 18f
private const val LensRefractionAmountDp = 14f

/** 所有模糊卡片共用的高光描边：上沿偏亮、下沿收暗，让玻璃有厚度。 */
internal val GlassHighlightStroke = EdgeStroke(
    width = 1.dp,
    bevel = 2.dp,
    color = Color.White.copy(alpha = 0.16f),
    primary = EdgeLightSource(0.5f, 0.1f, -0.2f, intensity = 0.8f),
    secondary = EdgeLightSource(0.5f, 0.95f, -0.5f, intensity = 0.25f),
    peak = EdgePeak.Axial,
)

/**
 * 页面壁纸那一层被记录成的 backdrop。
 *
 * 卡片上的玻璃**不再自己按坐标去采样壁纸**：那条路要求「面板坐标 − 卡片坐标」
 * 和壁纸的裁剪方式完全一致，显示缩放、内边距、容器变换任何一处不同就会错位，
 * 错位的那块还会因为少压了一层暗而在背景上留下一个高亮块。改成记录整层背景后，
 * 位置由 Miuix 的 backdrop 自己做坐标变换，天然逐像素对齐。
 */
object PageBackdrop {
    val layer = mutableStateOf<LayerBackdrop?>(null)
}

/**
 * 柔光玻璃卡片底板：取页面已经绘制好的背景层，化开后垫在卡片下面。
 *
 * 和毛玻璃的区别在模糊半径：毛玻璃把背景擦花，细节还在；柔光玻璃把背景化成一团有颜色的
 * 光，细节全没、饱和度提一点、边上再压一道上亮下暗的高光。所以卡片不再是背景的一块磨砂
 * 贴片，而是浮在背景上的一片光。
 *
 * 亮度刻意不比毛玻璃高：上面压的仍是暗色，只是从「黑色直接盖」换成「柔光提亮一点点」。
 * 卡片上那套亮字是按「卡片比图片暗」配的，底板一变亮，那套字就白配了。
 *
 * 在调用方的 Box 里使用，画在 Card 内部，这样按压反馈（倾斜/缩放）会带着它一起动。
 */

/**
 * 柔光玻璃底板（Modifier 版）：直接套在 Card 上，覆盖整张卡（含 insideMargin）。
 * 与 [SoftLightCardBackground] 使用同一组半径、饱和度和高光参数。
 */
fun Modifier.softLightGlass(
    backdrop: LayerBackdrop,
    shape: Shape,
    enabled: Boolean = true,
): Modifier = if (!enabled) {
    this
} else {
    drawBackdrop(
        backdrop = backdrop,
        pipeline = SoftLightGlassPipeline(shape),
        enabled = true,
    ).drawWithContent {
        drawContent()
        drawEdgeStroke(shape, GlassHighlightStroke)
    }
}

/**
 * 柔光玻璃 + 边缘折射的 backdrop pipeline。
 *
 * 先做原来的柔光模糊与调色，再在轮廓内侧一圈叠加 [lens]：边缘采样点按圆角矩形 SDF
 * 偏移，形成玻璃边缘对背景的弯折折射。值对象保证相同 shape 下不重复重建 shader。
 */
private data class SoftLightGlassPipeline(
    override val shape: Shape,
) : BackdropPipeline {
    override fun configureEffects(scope: BackdropEffectScope) {
        with(scope) {
            textureBlurEffect(
                blurRadiusX = SoftLightBlurRadius,
                blurRadiusY = SoftLightBlurRadius,
                colors = BlurColors(
                    blendColors = listOf(
                        BlendColorEntry(color = Color.Black.copy(alpha = CardTint)),
                        BlendColorEntry(
                            color = Color.White.copy(alpha = SoftLightTint),
                            mode = BlurBlendMode.SoftLight,
                        ),
                    ),
                    saturation = SoftLightSaturation,
                ),
            )
            lens(
                refractionHeight = LensRefractionHeightDp * density,
                refractionAmount = LensRefractionAmountDp * density,
            )
        }
    }
}

@Composable
fun BoxScope.SoftLightCardBackground(
    shape: Shape,
    modifier: Modifier = Modifier,
) {
    val backdrop = LocalWallpaperBackdrop.current ?: PageBackdrop.layer.value ?: return
    Box(modifier = modifier.matchParentSize().clip(shape)) {
        // 垫一层暗底：模糊结果如果存在半透明区域（边缘、变换过程中），
        // 透出来的就是这层暗色，而不是卡片背后那块更亮的壁纸。
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(Color.Black.copy(alpha = ScrimAlpha)),
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawBackdrop(
                    backdrop = backdrop,
                    pipeline = SoftLightGlassPipeline(shape),
                    enabled = true,
                ),
        )
        // 高光画在模糊层之上、clip 之内：上沿亮、下沿收暗，卡片因此有厚度、有边界。
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = SheenTop),
                            Color.Transparent,
                            Color.Black.copy(alpha = SheenBottom),
                        ),
                    ),
                ),
        )
        // 边缘高光：所有柔光卡片统一同一道 specular 描边。
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawWithContent {
                    drawContent()
                    drawEdgeStroke(shape, GlassHighlightStroke)
                },
        )
    }
}
