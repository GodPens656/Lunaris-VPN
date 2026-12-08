package dev.sever.client

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.sever.client.resources.Res
import dev.sever.client.resources.lunaris_flags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.compose.resources.imageResource
import kotlin.math.roundToInt

internal data class CountryFlag(val region: String, val offset: IntOffset, val size: IntSize)

private const val atlasColumns = 16
private const val atlasCellSize = 120
private const val atlasInset = 2
private const val backdropOpacity = 0.65f
private val backdropBlur = 96.dp

// The atlas uses 120 px cells with a 2 px inset. Each entry gives the artwork's unpadded size.
private val flagsByRegion = """
ac:116x84 ad:116x81 ae:116x58 af:116x77 ag:116x77 ai:116x58 al:116x83 am:116x58 ao:116x77 aq:116x77
ar:116x73 as:116x58 at:116x77 au:116x58 aw:116x77 ax:116x76 az:116x58 ba:116x58 bb:116x77 bd:116x70
be:116x101 bf:116x77 bg:116x70 bh:116x70 bi:116x70 bj:116x77 bl:116x77 bm:116x58 bn:116x58 bo:116x79
bq:116x77 br:116x81 bs:116x58 bt:116x77 bv:116x84 bw:116x77 by:116x58 bz:116x70 ca:116x58 cc:116x58
cd:116x87 cf:116x77 cg:116x77 ch:116x116 ci:116x77 ck:116x58 cl:116x77 cm:116x77 cn:116x77 co:116x77
cp:116x84 cr:116x70 cu:116x58 cv:116x69 cw:116x77 cx:116x58 cy:116x77 cz:116x77 de:116x70 dg:116x84
dj:116x77 dk:116x88 dm:116x58 do:116x77 dz:116x77 ea:116x84 ec:116x77 ee:116x74 eg:116x77 eh:116x58
er:116x58 es:116x77 et:116x58 eu:116x77 fi:116x71 fj:116x58 fk:116x58 fm:116x61 fo:116x84 fr:116x77
ga:116x87 gb:116x58 gd:116x70 ge:116x77 gf:116x77 gg:116x77 gh:116x77 gi:116x58 gl:116x77 gm:116x77
gn:116x77 gp:116x77 gq:116x77 gr:116x77 gs:116x58 gt:116x73 gu:116x63 gw:116x58 gy:116x70 hk:116x77
hm:116x58 hn:116x58 hr:116x58 ht:116x70 hu:116x58 ic:116x84 id:116x77 ie:116x58 il:116x84 im:116x58
in:116x77 io:116x58 iq:116x77 ir:116x67 is:116x84 it:116x77 je:116x70 jm:116x58 jo:116x58 jp:116x77
ke:116x77 kg:116x70 kh:116x74 ki:116x58 km:116x70 kn:116x77 kp:116x58 kr:116x77 kw:116x58 ky:116x58
kz:116x58 la:116x77 lb:116x77 lc:116x58 li:116x70 lk:116x58 lr:116x61 ls:116x77 lt:116x70 lu:116x70
lv:116x58 ly:116x58 ma:116x77 mc:116x93 md:116x58 me:116x58 mf:116x77 mg:116x77 mh:116x61 mk:116x58
ml:116x77 mm:116x77 mn:116x58 mo:116x77 mp:116x59 mq:116x77 mr:116x77 ms:116x58 mt:116x77 mu:116x77
mv:116x77 mw:116x77 mx:116x67 my:116x58 mz:116x77 na:116x77 nc:116x77 ne:116x100 nf:116x58 ng:116x58
ni:116x70 nl:116x77 no:116x84 np:96x116 nr:116x58 nu:116x58 nz:116x58 om:116x58 pa:116x77 pe:116x77
pf:116x77 pg:116x87 ph:116x58 pk:116x77 pl:116x73 pm:116x77 pn:116x58 pr:116x77 ps:116x58 pt:116x77
pw:116x73 py:116x64 qa:116x46 re:116x77 ro:116x77 rs:116x77 ru:116x77 rw:116x77 sa:116x77 sb:116x58
sc:116x58 sd:116x58 se:116x73 sg:116x77 sh:116x58 si:116x58 sj:116x84 sk:116x77 sl:116x77 sm:116x87
sn:116x77 so:116x77 sr:116x77 ss:116x58 st:116x58 sv:116x66 sx:116x77 sy:116x77 sz:116x77 ta:116x84
tc:116x58 td:116x77 tf:116x77 tg:116x72 th:116x77 tj:116x58 tk:116x58 tl:116x58 tm:116x77 tn:116x77
to:116x58 tr:116x77 tt:116x70 tv:116x58 tw:116x77 tz:116x77 ua:116x77 ug:116x77 um:116x61 un:116x84
us:116x61 uy:116x77 uz:116x58 va:116x116 vc:116x77 ve:116x77 vg:116x58 vi:116x77 vn:116x77 vu:116x70
wf:116x77 ws:116x58 xk:116x83 ye:116x77 yt:116x77 za:116x77 zm:116x77 zw:116x58
""".trim().split(Regex("\\s+")).mapIndexed { index, entry ->
    val region = entry.substringBefore(':')
    val (width, height) = entry.substringAfter(':').split('x')
    region to CountryFlag(
        region,
        IntOffset(index % atlasColumns * atlasCellSize + atlasInset, index / atlasColumns * atlasCellSize + atlasInset),
        IntSize(width.toInt(), height.toInt()),
    )
}.toMap()

private fun String.regionLetter(index: Int): Char? {
    if (getOrNull(index) != '\uD83C') return null
    val letter = getOrNull(index + 1)?.code ?: return null
    return if (letter in 0xDDE6..0xDDFF) 'a' + (letter - 0xDDE6) else null
}

internal fun String.flagAt(index: Int): CountryFlag? {
    val first = regionLetter(index) ?: return null
    val second = regionLetter(index + 2) ?: return null
    return flagsByRegion["$first$second"]
}

internal fun firstServerFlag(name: String): CountryFlag? = name.indices.firstNotNullOfOrNull(name::flagAt)

@Composable
internal fun FlagBackdrop(
    flag: CountryFlag?,
    portrait: Boolean,
    modifier: Modifier = Modifier,
    blurRadius: Dp = backdropBlur,
) {
    Crossfade(flag, modifier.clipToBounds(), animationSpec = tween(if (LocalScreenTransitions.current) 260 else 0)) { source ->
        if (source != null) {
            val bitmap by produceState<ImageBitmap?>(null, source.region) {
                value = withContext(Dispatchers.Default) {
                    Res.readBytes("files/flag_backdrops/${source.region}.png").decodeToImageBitmap()
                }
            }
            val blurModifier = if (blurRadius > 0.dp) {
                Modifier.blur(blurRadius, BlurredEdgeTreatment.Rectangle)
            } else {
                Modifier
            }
            Canvas(Modifier.fillMaxSize().then(blurModifier)) {
                val image = bitmap ?: return@Canvas
                val bounds = IntSize(size.width.roundToInt(), size.height.roundToInt())
                if (bounds.width <= 0 || bounds.height <= 0) return@Canvas
                if (portrait) {
                    // The hoist edge becomes the top edge of the portrait background.
                    withTransform({
                        translate(left = bounds.width.toFloat(), top = 0f)
                        rotate(90f, pivot = Offset.Zero)
                    }) {
                        drawImage(image, dstSize = IntSize(bounds.height, bounds.width),
                            alpha = backdropOpacity, filterQuality = FilterQuality.High)
                    }
                } else {
                    drawImage(image, dstSize = bounds, alpha = backdropOpacity, filterQuality = FilterQuality.High)
                }
            }
        }
    }
}

@Composable
internal fun FlagThumbnail(flag: CountryFlag, modifier: Modifier = Modifier) {
    val atlas = imageResource(Res.drawable.lunaris_flags)
    Canvas(modifier) {
        val fit = minOf(size.width / flag.size.width, size.height / flag.size.height)
        if (fit <= 0f || !atlas.contains(flag)) return@Canvas
        val width = (flag.size.width * fit).roundToInt().coerceAtLeast(1)
        val height = (flag.size.height * fit).roundToInt().coerceAtLeast(1)
        val origin = IntOffset((center.x - width / 2f).roundToInt(), (center.y - height / 2f).roundToInt())
        drawImage(atlas, srcOffset = flag.offset, srcSize = flag.size, dstOffset = origin,
            dstSize = IntSize(width, height), filterQuality = FilterQuality.Medium)
    }
}

private fun ImageBitmap.contains(flag: CountryFlag) =
    width >= flag.offset.x + flag.size.width && height >= flag.offset.y + flag.size.height
