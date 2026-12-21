package ru.relay.app

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import ru.relay.design.Colors

@Composable
fun Entrance(show: Boolean,finished: ()->Unit) {
    if(!show) return
    val progress=remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(1f,tween(1750,easing=LinearEasing))
        finished()
    }
    val paths=remember {
        val p1=Path().apply {
            moveTo(13f,44f)
            lineTo(26f,21f)
            cubicTo(29f,16f,34f,15f,39f,15f)
            lineTo(49f,15f)
        }
        val p2=Path().apply {
            moveTo(24f,49f)
            lineTo(37f,26f)
            lineTo(50f,26f)
        }
        val p3=Path().apply {
            moveTo(38f,49f)
            lineTo(50f,28f)
        }
        listOf(p1,p2,p3).map { path ->
            val measure=PathMeasure().apply { setPath(path,false) }
            measure to measure.length
        }
    }
    val segment=remember { Path() }
    val p=Colors.current
    val easeOut=CubicBezierEasing(0.16f,1f,0.3f,1f)
    val flyEase=CubicBezierEasing(0.4f,0f,0.2f,1f)
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { finished() } }) {
        val t=progress.value
        val fly=flyEase.transform(((t-.66f)/.34f).coerceIn(0f,1f))
        val targetX=17.dp
        val targetY=13.5.dp
        val dx=(maxWidth/2-32.dp)
        val dy=(maxHeight/2-28.dp-18.dp)
        // Backdrop + wordmark fade out together as logo glides to corner
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha=(1f-((t-.68f)/.28f).coerceIn(0f,1f))
        }.background(p.bg),contentAlignment=Alignment.Center) {
            val textIn=easeOut.transform(((t-.38f)/.24f).coerceIn(0f,1f))
            val textOut=((t-.66f)/.20f).coerceIn(0f,1f)
            androidx.compose.material3.Text(
                "Relay",
                Modifier.offset(y=56.dp).graphicsLayer {
                    alpha=(textIn*(1f-textOut)).coerceIn(0f,1f)
                    translationY=(1f-textIn)*14.dp.toPx()-textOut*10.dp.toPx()
                },
                fontSize=28.sp,
                fontWeight=FontWeight.Bold,
                letterSpacing=(-.5f+(1f-textIn)*2f).sp,
                color=p.ink
            )
        }
        // Animated vector logo: rounded tile + 3 staggered stroke-drawn paths
        val tileIn=easeOut.transform((t/.22f).coerceIn(0f,1f))
        val baseSize=30.dp
        val startScale=3.35f
        val currentScale=tileIn*(startScale+(1f-startScale)*fly)
        Canvas(
            Modifier.offset(x=targetX,y=targetY).size(baseSize).graphicsLayer {
                translationX=dx.toPx()*(1f-fly)
                translationY=dy.toPx()*(1f-fly)
                scaleX=currentScale
                scaleY=currentScale
                alpha=tileIn.coerceIn(0f,1f)
            }
        ) {
            val s=size.width/64f
            scale(s,s,pivot=androidx.compose.ui.geometry.Offset.Zero) {
                drawRoundRect(
                    color=Color(0xff9dbfff),
                    size=androidx.compose.ui.geometry.Size(64f,64f),
                    cornerRadius=CornerRadius(18f,18f)
                )
                val ranges=listOf(0.10f to 0.42f, 0.20f to 0.50f, 0.30f to 0.56f)
                val stroke=Stroke(width=5.8f,cap=StrokeCap.Round,join=StrokeJoin.Round)
                paths.forEachIndexed { i,(measure,len) ->
                    val (start,end)=ranges[i]
                    val drawFrac=easeOut.transform(((t-start)/(end-start)).coerceIn(0f,1f))
                    if(drawFrac>0.001f) {
                        segment.reset()
                        measure.getSegment(0f,len*drawFrac,segment,true)
                        drawPath(segment,color=Color(0xff0f1d36),style=stroke)
                    }
                }
            }
        }
    }
}