package dev.avsong.ui.library

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp

internal val PlaylistCoverShape = RoundedCornerShape(14.dp)

private val PlaylistCoverBoundsTransform = BoundsTransform { _, _ ->
    tween<Rect>(durationMillis = 420, easing = FastOutSlowInEasing)
}

@OptIn(ExperimentalSharedTransitionApi::class)
internal fun SharedTransitionScope.playlistCoverSharedElement(
    modifier: Modifier,
    sharedContentState: SharedTransitionScope.SharedContentState?,
    animatedVisibilityScope: AnimatedVisibilityScope?,
): Modifier {
    if (sharedContentState == null || animatedVisibilityScope == null) return modifier
    return modifier.sharedElement(
        sharedContentState = sharedContentState,
        animatedVisibilityScope = animatedVisibilityScope,
        boundsTransform = PlaylistCoverBoundsTransform,
        clipInOverlayDuringTransition = OverlayClip(PlaylistCoverShape),
    )
}
