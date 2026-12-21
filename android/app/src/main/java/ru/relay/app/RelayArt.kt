package ru.relay.app

import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import kotlin.math.*

private fun face() = Path().apply {
    moveTo(-51f,-4f)
    lineTo(-9f,-25f);quadraticTo(0f,-29f,9f,-25f)
    lineTo(51f,-4f);quadraticTo(59f,0f,51f,4f)
    lineTo(9f,25f);quadraticTo(0f,29f,-9f,25f)
    lineTo(-51f,4f);quadraticTo(-59f,0f,-51f,-4f)
    close()
}

private fun trace(vararg points: Int) = PathMeasure().apply {
    val path=Path()
    path.moveTo(points[0].toFloat(),points[1].toFloat())
    for(i in 2 until points.size step 2) path.lineTo(points[i].toFloat(),points[i+1].toFloat())
    setPath(path,false)
}

@Composable
fun Art(connected: Boolean,busy: Boolean,moving: Boolean,light: Boolean,modifier: Modifier) {
    val spread=animateFloatAsState(if(connected) 1f else 0f,
        tween(if(connected)840 else 640,easing=CubicBezierEasing(.23f,.76f,.25f,1f)),label="layers")
    val power=animateFloatAsState(if(connected)1f else 0f,
        tween(durationMillis=if(connected)780 else 260,delayMillis=if(connected)540 else 0,
            easing=FastOutSlowInEasing),label="top light")
    val phase=remember { Animatable(0f) }
    val reduce=!android.animation.ValueAnimator.areAnimatorsEnabled()
    LaunchedEffect(moving,busy,connected,reduce) {
        if(moving && !reduce && (busy || connected)) {
            phase.snapTo(0f)
            phase.animateTo(1f,infiniteRepeatable(tween(if(busy)1250 else 5100,easing=LinearEasing)))
        }
    }
    Box(modifier.drawWithCache {
        val x=size.width*.791f
        val y=size.height*.486f
        val unit=min(size.width/322f,size.height/155f)
        val lines=listOf(
            trace(-105,-96,-77,-68,-45,-68,-12,-35,-12,0),
            trace(-39,-103,-39,-82,-5,-48,-5,-10),
            trace(14,-102,14,-63,3,-52,3,-4),
            trace(78,-96,41,-59,41,-43,17,-19,17,0),
            trace(94,-52,70,-52,47,-29,47,-17,30,0),
            trace(94,-12,70,-12,58,0,34,0),
            trace(98,39,75,39,52,16,21,16),
            trace(88,80,62,54,62,38,38,14,24,14),
            trace(32,112,32,63,12,43,12,8),
            trace(-5,111,-5,77,2,70,2,15),
            trace(-84,113,-48,77,-48,64,-16,32,-16,0),
            trace(-102,88,-79,65,-68,65,-33,30,-33,8)
        )
        val rails=lines.map { m -> Path().apply { m.getSegment(0f,m.length,this,true) } }
        val tail=Path()
        val pathStroke=Stroke(.85f,cap=StrokeCap.Round,join=StrokeJoin.Round)
        val edge=Color(0xff9ec6ff)
        val signal=if(light)Color(0xff386bd0) else Color(0xff97c6ff)
        val traceColor=if(light)Color(0xff5275ae) else Color(0xff87a2ca)
        val lid=face()
        val wall=Path().apply {
            moveTo(-55f,0f);lineTo(-55f,9f);quadraticTo(-55f,11f,-51f,13f)
            lineTo(-9f,34f);quadraticTo(0f,38f,9f,34f)
            lineTo(51f,13f);quadraticTo(55f,11f,55f,9f)
            lineTo(55f,0f);close()
        }
        val shell=Brush.horizontalGradient(0f to Color(0xff50688b),.07f to Color(0xff2b3c58),
            .43f to Color(0xff465977),.5f to Color(0xff7188ac),.58f to Color(0xff2e405e),
            .94f to Color(0xff1a2539),1f to Color(0xff495d7d),startX=-55f,endX=55f)
        val glass=Brush.linearGradient(listOf(Color(0xff6d82a2),Color(0xff344661),Color(0xff25354e)),
            Offset(-32f,-30f),Offset(42f,27f))
        val cover=Brush.linearGradient(listOf(Color(0xffebf4ff),Color(0xff9ec0fc),Color(0xff638ed5)),
            Offset(-26f,-30f),Offset(26f,27f))
        val halo=Brush.radialGradient(listOf(Color(0xff558dff).copy(.24f),Color.Transparent),Offset.Zero,83f)
        val badgeOutline=Stroke(7.5f,cap=StrokeCap.Round,join=StrokeJoin.Round)
        val badgeStroke=Stroke(4.5f,cap=StrokeCap.Round,join=StrokeJoin.Round)
        val neon=Brush.linearGradient(listOf(Color(0xfff1ffff),Color(0xff5dffff),Color(0xff1ccafd)),
            Offset(-15f,-19f),Offset(12f,4f))
        val badge=Path().apply {
            moveTo(-16f,-2f);lineTo(-9f,-14f);quadraticTo(-7f,-18f,0f,-18f);lineTo(10f,-18f)
            moveTo(-7f,3f);lineTo(0f,-9f);lineTo(11f,-9f)
            moveTo(4f,3f);lineTo(11f,-8f)
        }
        onDrawBehind {
            val a=spread.value
            val wave=phase.value
            val flow=if(reduce || !moving)0f else if(busy)1f else a*.78f
            withTransform({translate(x,y);scale(unit,unit,Offset.Zero)}) {
                drawCircle(halo,83f,Offset.Zero,alpha=a)
                lines.forEachIndexed { index,m ->
                    drawPath(rails[index],traceColor.copy(.26f),style=pathStroke)
                    drawCircle(traceColor.copy(.52f),1.55f,m.getPosition(m.length*.37f))
                    if(flow>0f) {
                        val t=(wave*(if(busy)1 else 2)+index*.381966f)%1f
                        val end=t*m.length
                        tail.rewind()
                        m.getSegment(max(0f,end-17f),end,tail,true)
                        val intensity=flow*sin(t*PI).toFloat()
                        drawPath(tail,signal.copy(.68f*intensity),style=pathStroke)
                        val head=m.getPosition(end)
                        drawCircle(signal.copy(.18f*intensity),4f,head)
                        drawCircle(signal.copy(intensity),1.6f,head)
                    }
                }
                val breath=if(reduce)0f else sin(wave*2*PI).toFloat()*1.3f*a
                translate(0f,breath-3f) {
                    translate(0f,13f+25f*a) { drawPath(lid,Color.Black.copy(.21f)) }
                    for(level in 1 downTo -1) {
                        if(a==0f && level!=-1) continue
                        translate(0f,level*25f*a) {
                            drawPath(wall,shell)
                            drawPath(wall,edge.copy(.62f),style=Stroke(.8f))
                            drawPath(lid,glass)
                            if(level==-1) drawPath(lid,cover,alpha=.33f+.67f*a)
                            drawPath(lid,edge.copy(.82f),style=Stroke(1.05f))
                            val led=lerp(Color(0xff7086a3),Color(0xffddf6ff),a)
                            drawLine(led,Offset(-43f,13f),Offset(-23f,23f),1.65f,StrokeCap.Round)
                            for(i in 0..2) drawLine(led,Offset(14f+i*8,26f-i*4),Offset(18f+i*8,24f-i*4),1.7f,StrokeCap.Round)
                            if(level==-1) {
                                scale(.87f,.87f,Offset.Zero) { drawPath(lid,Color.White.copy(.46f),style=Stroke(.85f)) }
                                withTransform({ translate(-6f,4f);scale(1.48f,.77f,Offset.Zero);rotate(45f,Offset.Zero) }) {
                                    drawPath(badge,Color(0xff162948),style=badgeOutline)
                                    val lit=power.value
                                    if(lit>0f) clipRect(-22f,-26f,-22f+42f*lit,10f) {
                                        drawPath(badge,neon,alpha=min(1f,lit*4f),style=badgeStroke)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    })
}