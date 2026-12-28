package ru.relay.app

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import ru.relay.design.*

import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.*

@Composable
internal fun Navigation(s: Screen, tab: Int, choose: (Int)->Unit) {
    val p=Colors.current
    val icons=listOf(R.drawable.vad_house,R.drawable.vad_layout_grid,R.drawable.vad_globe,R.drawable.vad_settings)
    val titles=listOf(s.t("Главная","Home"),s.t("Приложения","Apps"),s.t("Сайты","Web"),s.t("Настройки","Settings"))
    val position=animateFloatAsState(tab.toFloat(),tween(290,easing=FastOutSlowInEasing),label="activeTab")
    BoxWithConstraints(Modifier.fillMaxWidth().background(p.surface)) {
        val step=maxWidth/4
        HorizontalDivider(color=p.border,thickness=.65.dp)
        Box(Modifier.offset { IntOffset((step.toPx()*(position.value+.5f)-16.dp.toPx()).roundToInt(),0) }
            .size(32.dp,2.dp).background(p.accent,RoundedCornerShape(1.dp)))
        Row(Modifier.fillMaxWidth().padding(top=8.dp,bottom=6.dp)) {
            titles.forEachIndexed { index,title ->
                val selected=index==tab
                val color by animateColorAsState(if(selected)p.accent else p.muted,tween(230),label="tint")
                Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                    .selectable(selected,role=Role.Tab) {choose(index)}.padding(bottom=4.dp),
                    horizontalAlignment=Alignment.CenterHorizontally) {
                    Box(Modifier.size(32.dp),contentAlignment=Alignment.Center) {
                        Glyph(icons[index],null,23,color)
                    }
                    Text(title,color=color,fontSize=if(step<88.dp)10.sp else 11.5.sp,lineHeight=16.sp,
                        maxLines=1,overflow=TextOverflow.Ellipsis,fontWeight=if(selected)FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
    }
}

@Composable
internal fun PlanetArt(modifier: Modifier, tint: Color, pulse: () -> Float = { 0f }) {
    Box(modifier,contentAlignment=Alignment.Center) {
        Spacer(Modifier.matchParentSize().drawWithCache {
            val h=size.height
            val radius=minOf(h*.61f,size.width*.5f)
            val haze=Brush.radialGradient(listOf(tint.copy(.105f),tint.copy(.035f),tint.copy(0f)),
                center=Offset(size.width/2,h/2),radius=radius)
            val sparkle=Path().apply {
                moveTo(0f,-1f)
                quadraticTo(.12f,-.12f,.84f,0f)
                quadraticTo(.12f,.12f,0f,1f)
                quadraticTo(-.12f,.12f,-.84f,0f)
                quadraticTo(-.12f,-.12f,0f,-1f)
                close()
            }
            onDrawBehind {
                val light=pulse()
                drawRect(haze,alpha=.72f+.28f*light)
                fun star(x:Float,y:Float,r:Float,opacity:Float) {
                    translate(center.x+x*h,center.y+y*h) {
                        scale(r*h,r*h,pivot=Offset.Zero) {
                            drawPath(sparkle,tint.copy(opacity))
                        }
                    }
                }
                star(-.39f,-.16f,.034f,.63f+.24f*light)
                star(.385f,.16f,.026f,.86f-.22f*light)
                drawCircle(tint.copy(.52f),h*.008f,center+Offset(-.32f*h,.21f*h))
                drawCircle(tint.copy(.36f),h*.006f,center+Offset(-.53f*h,.045f*h))
                drawCircle(tint.copy(.54f),h*.008f,center+Offset(.50f*h,-.085f*h))
            }
        })
        Icon(painterResource(R.drawable.relay_mark),null,Modifier.fillMaxHeight(.54f).aspectRatio(1f),tint)
    }
}

@Composable
private fun RelayPlanet(live: Boolean, busy: Boolean, moving: Boolean, size: Dp) {
    val p=Colors.current
    val tint by animateColorAsState(if(live||busy)p.accent else p.accent.copy(.88f),tween(320),label="planet")
    val light=remember { Animatable(0f) }
    LaunchedEffect(live,busy,moving) {
        if(moving && (live||busy) && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            light.snapTo(0f)
            light.animateTo(1f,infiniteRepeatable(tween(if(busy)680 else 2300,easing=FastOutSlowInEasing),
                repeatMode=RepeatMode.Reverse))
        } else light.snapTo(0f)
    }
    PlanetArt(Modifier.fillMaxWidth().height(size*.91f),tint){light.value}
}

@Composable
private fun Uptime(s: Screen, moving: Boolean) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(s.startedAt,moving) {
        if(moving) while(true) {
            now=SystemClock.elapsedRealtime()
            delay(1000L)
        }
    }
    val elapsed=(now-s.startedAt).coerceAtLeast(0L)/1000L
    val text=String.format(Locale.ROOT,"%02d:%02d:%02d",elapsed/3600,elapsed/60%60,elapsed%60)
    Text(s.t("Время работы: ","Uptime: ")+text,fontSize=13.sp,lineHeight=18.sp,color=Colors.current.muted)
}

@Composable
internal fun Dashboard(s: Screen,m: RelayModel,moving: Boolean,editor: (Boolean)->Unit,
                       customize: ()->Unit, launch: (Service)->Unit, permission: @Composable ()->Unit) {
    val p=Colors.current
    val live=s.running && !s.paused && s.details.isNotBlank()
    val subtitle=when {
        s.busy -> s.t("Проверка соединения","Checking connection")
        !s.hasProxy -> s.t("Нет прокси","No proxy")
        !s.running || s.paused -> s.t("Прокси отключён","Proxy off")
        s.active -> s.t("Прокси активен","Proxy active")
        else -> s.t("Локальный прокси","Local proxy")
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(p.surface.copy(.36f)).heightIn(min=65.dp)
                .padding(start=19.dp,end=6.dp),verticalAlignment=Alignment.CenterVertically) {
            Glyph(R.drawable.relay_mark,null,34,p.accent)
            Column(Modifier.weight(1f).padding(horizontal=11.dp,vertical=8.dp)) {
                Text("Relay",fontSize=18.sp,fontWeight=FontWeight.SemiBold,lineHeight=22.sp)
                Text(subtitle,color=p.muted,fontSize=13.sp,lineHeight=17.sp)
            }
            if(s.hasProxy && !s.paused) IconButton(onClick=m::check,enabled=!s.busy) {
                if(s.busy) CircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp)
                else Glyph(R.drawable.vad_refresh_cw,s.t("Проверить","Check"),20,p.muted)
            }
        }
        HorizontalDivider(color=p.border,thickness=.65.dp)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val h=maxHeight
            val diameter=(h*.32f).coerceIn(118.dp,226.dp).coerceAtMost(maxWidth*.53f)
            val gap=(h*.022f).coerceIn(7.dp,17.dp)
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=h)
                .padding(horizontal=13.dp),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.SpaceEvenly) {
                Column(Modifier.widthIn(max=530.dp).padding(top=gap,bottom=gap),horizontalAlignment=Alignment.CenterHorizontally) {
                    RelayPlanet(live,s.busy,moving,diameter)
                    Spacer(Modifier.height(gap))
                    if(s.hasProxy) {
                        val status=when {
                            s.busy -> s.t("Проверяем…","Checking…")
                            !s.running || s.paused -> s.t("Отключено","Disconnected")
                            !live -> s.t("Не проверен","Unverified")
                            else -> s.t("Подключено","Connected")
                        }
                        val tone=if(s.busy)p.accent else if(!live)p.muted else if(s.light)Color(0xff26754c) else Color(0xff8adca7)
                        Row(Modifier.border(.85.dp,p.border,CircleShape).padding(horizontal=12.dp,vertical=5.dp),
                            verticalAlignment=Alignment.CenterVertically) {
                            Box(Modifier.size(7.dp).background(tone,CircleShape))
                            Spacer(Modifier.width(7.dp))
                            Text(status,fontSize=12.sp,lineHeight=16.sp,color=tone)
                        }
                        val latency=s.details.substringAfterLast(" · ","").substringBefore(" ").toLongOrNull()
                        val details=listOfNotNull(s.scheme.uppercase(),
                            latency?.let { "$it"+s.t(" мс"," ms") },
                            if(s.running && s.port>0)"127.0.0.1:${s.port}" else null).joinToString("  ·  ")
                        Column(Modifier.clip(RoundedCornerShape(14.dp)).clickable(enabled=!s.busy,
                            onClickLabel=s.t("Изменить прокси","Edit proxy")){ editor(false) }
                            .padding(horizontal=12.dp,vertical=gap),horizontalAlignment=Alignment.CenterHorizontally) {
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Text(s.name.ifBlank{s.address},Modifier.weight(1f,fill=false),fontSize=23.sp,
                                    lineHeight=29.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                                Spacer(Modifier.width(8.dp))
                                Glyph(R.drawable.vad_pencil,null,15,p.muted)
                            }
                            Spacer(Modifier.height(5.dp))
                            Text(details,color=p.muted,fontSize=14.sp,lineHeight=20.sp,textAlign=TextAlign.Center)
                        }
                        val start=s.paused || !s.running
                        Button(onClick={ if(!s.running && !s.paused) m.check() else m.toggle() },
                            enabled=!s.busy,shape=RoundedCornerShape(12.dp),
                            border=BorderStroke(.8.dp,p.muted.copy(.26f)),modifier=Modifier.heightIn(min=46.dp),
                            colors=ButtonDefaults.buttonColors(containerColor=if(start)p.accent else p.action,
                                contentColor=if(start)MaterialTheme.colorScheme.onPrimary else p.ink)) {
                            Glyph(R.drawable.vad_power,null,18,LocalContentColor.current)
                            Spacer(Modifier.width(9.dp))
                            Text(if(start)s.t("Подключиться","Connect") else s.t("Отключиться","Disconnect"),fontSize=15.sp)
                        }
                        if(s.startedAt>0 && s.running && !s.paused) {
                            Spacer(Modifier.height(gap))
                            Uptime(s,moving)
                        }
                        permission()
                    } else {
                        Text(s.t("Добавьте прокси","Add a proxy"),fontWeight=FontWeight.SemiBold,fontSize=23.sp)
                        Text("Relay  ·  HTTP  ·  HTTPS  ·  SOCKS5",Modifier.padding(top=6.dp,bottom=18.dp),color=p.muted,fontSize=13.sp)
                        Action(s.t("Из буфера обмена","Paste from clipboard"),{editor(true)},
                            Modifier.widthIn(max=278.dp).fillMaxWidth().heightIn(min=48.dp),primary=true,
                            symbol=R.drawable.vad_clipboard,enabled=s.ready&&!s.busy)
                        TextButton(onClick={editor(false)},enabled=s.ready&&!s.busy) {
                            Glyph(R.drawable.vad_pencil,null,16,p.ink)
                            Spacer(Modifier.width(8.dp))
                            Text(s.t("Ввести вручную","Enter manually"),color=p.ink)
                        }
                    }
                    if(s.error.isNotBlank()) Text(s.error,Modifier.padding(9.dp),color=MaterialTheme.colorScheme.error,
                        fontSize=14.sp,textAlign=TextAlign.Center)
                }
                QuickAccess(s,customize,launch)
            }
        }
    }
}
