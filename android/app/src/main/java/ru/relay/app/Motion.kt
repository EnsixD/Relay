package ru.relay.app

import android.animation.ValueAnimator
import android.app.Activity
import android.os.Build
import android.view.animation.PathInterpolator

// Android owns the launch logo. Fade the existing surface in place, without
// a second logo in Compose or a delay on a warm resume.
internal fun Activity.fadeLaunchScreen() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    splashScreen.setOnExitAnimationListener { splash ->
        if (!ValueAnimator.areAnimatorsEnabled()) {
            splash.remove()
            return@setOnExitAnimationListener
        }
        val icon = splash.iconView
        icon?.animate()?.alpha(0f)?.setDuration(150L)?.start()
        splash.animate()
            .setStartDelay(if (icon != null) 100L else 0L)
            .setDuration(260L)
            .setInterpolator(PathInterpolator(.2f, 0f, .25f, 1f))
            .alpha(0f)
            .withEndAction { splash.remove() }
            .start()
    }
}
