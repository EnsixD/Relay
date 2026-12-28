package ru.relay.app

import android.graphics.Bitmap
import android.graphics.drawable.Drawable

internal fun thumbnail(icon: Drawable, px: Int): Bitmap {
    val bitmap=Bitmap.createBitmap(px,px,Bitmap.Config.ARGB_8888)
    icon.mutate().apply {
        setBounds(0,0,px,px)
        draw(android.graphics.Canvas(bitmap))
    }
    return bitmap
}

// Some launchers pad legacy icons inside the drawable. Keep the actual artwork
// intact and fit its visible bounds into the shared square used by the row.
internal fun launcherThumbnail(icon: Drawable, px: Int): Bitmap {
    // Render both layers into one square. Compose supplies the same corner mask
    // for every service, independently of the phone manufacturer's launcher.
    if(icon is android.graphics.drawable.AdaptiveIconDrawable) {
        val bitmap=Bitmap.createBitmap(px,px,Bitmap.Config.ARGB_8888)
        val canvas=android.graphics.Canvas(bitmap)
        val inset=(px*android.graphics.drawable.AdaptiveIconDrawable.getExtraInsetFraction()).toInt()
        for(layer in listOfNotNull(icon.background,icon.foreground)) {
            layer.mutate().apply {
                setBounds(-inset,-inset,px+inset,px+inset)
                draw(canvas)
            }
        }
        return bitmap
    }
    val bitmap=thumbnail(icon,px)
    val pixels=IntArray(px*px)
    bitmap.getPixels(pixels,0,px,0,0,px,px)
    var left=px
    var top=px
    var right=-1
    var bottom=-1
    for(y in 0 until px) for(x in 0 until px) {
        if((pixels[y*px+x] ushr 24)<16) continue
        left=minOf(left,x)
        right=maxOf(right,x)
        top=minOf(top,y)
        bottom=maxOf(bottom,y)
    }
    if(right<left || bottom<top) return bitmap
    return Bitmap.createBitmap(bitmap,left,top,right-left+1,bottom-top+1)
}
