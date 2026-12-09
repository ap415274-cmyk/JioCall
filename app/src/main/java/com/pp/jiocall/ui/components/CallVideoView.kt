package com.pp.jiocall.ui.components

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pp.jiocall.sip.VideoGeometry
import com.pp.jiocall.sip.VideoSurfaceTarget

/**
 * The far end's video: a TextureView the H.264 decoder / PJSIP renderer draws into.
 * Using TextureView lets Compose clip rounded PiP corners and WhatsApp-style full-screen
 * cover scaling cleanly without SurfaceFlinger hardware-layer bleed-through.
 */
@Composable
fun RemoteVideoSurface(
    media: VideoSurfaceTarget,
    modifier: Modifier = Modifier,
    coverSameOrientation: Boolean = false,
) {
    val aspect by media.remoteAspectState.collectAsStateWithLifecycle()
    SizedVideoBox(
        aspect = aspect,
        modifier = modifier,
        coverSameOrientation = coverSameOrientation,
    ) { childModifier ->
        ManagedVideoSurface(
            targetKey = media,
            modifier = childModifier,
            opaque = true,
            onAttach = media::setRemoteSurface,
            onDetach = media::clearRemoteSurface,
        )
    }
}

/**
 * Our own camera, small, in the corner.
 */
@Composable
fun LocalPreviewSurface(
    media: VideoSurfaceTarget,
    modifier: Modifier = Modifier,
    coverSameOrientation: Boolean = false,
) {
    val aspect by media.previewAspectState.collectAsStateWithLifecycle()
    SizedVideoBox(
        aspect = aspect,
        modifier = modifier,
        coverSameOrientation = coverSameOrientation,
    ) { childModifier ->
        ManagedVideoSurface(
            targetKey = media,
            modifier = childModifier,
            opaque = true,
            onAttach = media::setPreviewSurface,
            onDetach = media::clearPreviewSurface,
        )
    }
}

@Composable
private fun SizedVideoBox(
    aspect: Float,
    modifier: Modifier = Modifier,
    coverSameOrientation: Boolean,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val (w, h) = VideoGeometry.fitVideoSize(
            boxWidth = maxWidth.value,
            boxHeight = maxHeight.value,
            videoAspect = aspect,
            coverSameOrientation = coverSameOrientation,
        )
        content(Modifier.requiredSize(width = w.dp, height = h.dp))
    }
}

@Composable
private fun ManagedVideoSurface(
    targetKey: VideoSurfaceTarget,
    modifier: Modifier,
    opaque: Boolean,
    onAttach: (Surface) -> Unit,
    onDetach: (Surface) -> Unit,
) {
    key(targetKey) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                TextureView(context).apply {
                    isOpaque = opaque
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            surfaceTexture: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) {
                            attachTextureIfNeeded(this@apply, surfaceTexture, onAttach)
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surfaceTexture: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) {
                            if (this@apply.tag == null) {
                                attachTextureIfNeeded(this@apply, surfaceTexture, onAttach)
                            }
                        }

                        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                            detachAndRelease(this@apply, onDetach)
                            return true
                        }

                        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                    }
                }
            },
            update = { view ->
                val st = view.surfaceTexture
                if (view.isAvailable && st != null && view.tag == null) {
                    attachTextureIfNeeded(view, st, onAttach)
                }
            },
            onRelease = { view ->
                detachAndRelease(view, onDetach)
            },
        )
    }
}

private fun attachTextureIfNeeded(
    view: TextureView,
    surfaceTexture: SurfaceTexture,
    onAttach: (Surface) -> Unit,
) {
    if (view.tag is Surface) return
    val surface = Surface(surfaceTexture)
    if (surface.isValid) {
        view.tag = surface
        onAttach(surface)
    } else {
        surface.release()
    }
}

private fun detachAndRelease(view: TextureView, onDetach: (Surface) -> Unit) {
    val stale = view.tag as? Surface ?: return
    view.tag = null
    runCatching { onDetach(stale) }
    runCatching { stale.release() }
}
