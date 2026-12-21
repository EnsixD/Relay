package ru.relay.app

import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.*
import ru.relay.design.Colors
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput

@Composable
fun Entrance(show: Boolean,finished: ()->Unit) {
    if(!show) return
    val progress=remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(1f,tween(1540,easing=LinearEasing))
        finished()
    }
    val p=Colors.current
    BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { finished() } }) {
        val x=(maxWidth/2-32.dp)
        val y=(maxHeight/2-28.dp)
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha=(1-(progress.value-.68f)/.32f).coerceIn(0f,1f)
        }.background(p.bg),contentAlignment=Alignment.Center) {
            androidx.compose.material3.Text("Relay",Modifier.offset(y=68.dp).graphicsLayer {
                alpha=((progress.value-.16f)*5).coerceIn(0f,1f)
                translationY=(1-alpha)*12.dp.toPx()
            },fontSize=28.sp,fontWeight=androidx.compose.ui.text.font.FontWeight.Bold)
        }
        Image(painterResource(R.drawable.relay),null,
            Modifier.offset(x=17.dp,y=13.5.dp).size(30.dp).graphicsLayer {
                val t=progress.value
                val fly=FastOutSlowInEasing.transform(((t-.66f)/.34f).coerceIn(0f,1f))
                val pop=FastOutSlowInEasing.transform((t/.28f).coerceIn(0f,1f))
                translationX=x.toPx()*(1-fly)
                translationY=y.toPx()*(1-fly)
                scaleX=1f+2.35f*pop*(1-fly)
                scaleY=scaleX
            })
    }
}