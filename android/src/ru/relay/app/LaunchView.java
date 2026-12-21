package ru.relay.app;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.*;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.view.animation.LinearInterpolator;

/** Draw the three strokes in the same 64-unit coordinate system as relay.svg. */
final class LaunchView extends View {
    private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint type=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final PathMeasure[] lines=new PathMeasure[3];
    private final Path segment=new Path();
    private final float dp=getResources().getDisplayMetrics().density;
    private final ValueAnimator assembly=ValueAnimator.ofFloat(0,1);
    private final ValueAnimator transition=ValueAnimator.ofFloat(0,1);
    private final WebView content;
    private float targetX,targetY,targetSize;
    private final int background;
    private boolean ready,assembled,started;
    private float time,exit;
    private final Runnable timeout=this::contentReady;

    LaunchView(Context context,WebView content,boolean light){
        super(context);
        this.content=content;
        targetX=29.5f*dp;targetY=28*dp;targetSize=27*dp;
        background=light?0xfff0f5f2:0xff202629;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setClickable(true);
        type.setColor(light?0xff192b25:0xfff6faf8);
        type.setTypeface(Typeface.create(Typeface.SANS_SERIF,Typeface.BOLD));
        type.setTextAlign(Paint.Align.CENTER);
        type.setTextSize(32*dp);
        type.setLetterSpacing(-.04f);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        ink.setStrokeWidth(5.8f);
        Path path=new Path();
        path.moveTo(13,44);path.lineTo(26,21);path.cubicTo(29,16,34,15,39,15);path.lineTo(49,15);
        lines[0]=new PathMeasure(path,false);
        path=new Path();path.moveTo(24,49);path.lineTo(37,26);path.lineTo(50,26);
        lines[1]=new PathMeasure(path,false);
        path=new Path();path.moveTo(38,49);path.lineTo(50,28);
        lines[2]=new PathMeasure(path,false);

        assembly.setDuration(1510);
        assembly.setInterpolator(new LinearInterpolator());
        assembly.addUpdateListener(a->{time=a.getAnimatedFraction();invalidate();});
        assembly.addListener(new AnimatorListenerAdapter(){
            @Override public void onAnimationEnd(Animator a){assembled=true;reveal();}
        });
        transition.setDuration(550);
        transition.setInterpolator(new android.view.animation.PathInterpolator(.45f,0,.18f,1));
        transition.addUpdateListener(a->{exit=a.getAnimatedFraction();invalidate();});
        transition.addListener(new AnimatorListenerAdapter(){
            @Override public void onAnimationEnd(Animator a){
                content.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
                content.evaluateJavascript("document.documentElement.classList.remove('landing')",null);
                if(getParent()!=null)((ViewGroup)getParent()).removeView(LaunchView.this);
            }
        });
    }
    void start(){
        if(started||!isAttachedToWindow())return;
        started=true;
        postDelayed(timeout,3500);
        assembly.start();
    }
    void setDestination(float x,float y,float size,float viewportWidth){
        if(viewportWidth<=0||size<=0||transition.isStarted())return;
        float scale=content.getWidth()/viewportWidth;
        targetX=x*scale;targetY=y*scale;targetSize=size*scale;
    }
    void contentReady(){ready=true;reveal();}
    private void reveal(){
        if(assembled&&ready&&isAttachedToWindow()&&!transition.isStarted()){
            removeCallbacks(timeout);
            transition.start();
        }
    }
    @Override protected void onDetachedFromWindow(){
        removeCallbacks(timeout);
        assembly.removeAllListeners();transition.removeAllListeners();
        assembly.cancel();transition.cancel();
        super.onDetachedFromWindow();
    }
    private static float smooth(float t){
        t=Math.min(1,Math.max(0,t));return t*t*(3-2*t);
    }
    private static float out(float t){
        t=1-Math.min(1,Math.max(0,t));return 1-t*t*t;
    }
    @Override protected void onDraw(Canvas canvas){
        float x=getWidth()*.5f,y=getHeight()*.5f-25*dp;
        float fade=smooth((exit-.12f)/.88f);
        canvas.drawColor((background&0xffffff)|(Math.round(255*(1-fade))<<24));
        float plate=out(time/.31f);
        float title=smooth((time-.54f)/.26f);
        type.setAlpha(Math.round(255*title*(1-smooth(exit*2.7f))));
        canvas.drawText("Relay",x,y+(95+12*(1-title))*dp,type);

        // The WebView leaves this slot empty throughout the flight.
        float size=(96+5*smooth((time-.46f)/.19f)-5*smooth((time-.65f)/.18f))*dp;
        float scale=(size+(targetSize-size)*exit)/64;
        canvas.save();
        canvas.translate(x+(targetX-x)*exit+18*dp*exit*(1-exit),y+(targetY-y)*exit);
        canvas.scale(scale,scale);
        canvas.translate(-32,-32);
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(0xffbefb9a);
        ink.setAlpha(Math.round(255*plate));
        float edge=27*(1-plate);
        canvas.drawRoundRect(edge,edge,64-edge,64-edge,18,18,ink);
        ink.setStyle(Paint.Style.STROKE);
        for(int i=0;i<3;i++){
            float phase=(time-.09f-.136f*i)/.38f;
            if(phase<=0)continue;
            float travel=1-out(phase);
            canvas.save();
            canvas.translate((-10+10*i)*travel,16*travel);
            ink.setColor(0xff142016);
            ink.setAlpha(Math.round(255*smooth(phase*3)));
            segment.rewind();
            lines[i].getSegment(0,lines[i].getLength()*smooth(phase),segment,true);
            canvas.drawPath(segment,ink);
            canvas.restore();
        }
        canvas.restore();
    }
}
