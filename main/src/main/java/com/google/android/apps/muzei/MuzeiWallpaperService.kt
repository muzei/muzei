/*
 * Copyright 2014 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.apps.muzei

import android.annotation.SuppressLint
import android.app.Presentation
import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.util.DisplayMetrics
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewConfiguration
import androidx.annotation.RequiresApi
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.os.UserManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.coroutineScope
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.google.android.apps.muzei.featuredart.BuildConfig.FEATURED_ART_AUTHORITY
import com.google.android.apps.muzei.notifications.NotificationUpdater
import com.google.android.apps.muzei.render.ArtworkRenderer
import com.google.android.apps.muzei.render.ImageLoader
import com.google.android.apps.muzei.room.Artwork
import com.google.android.apps.muzei.room.MuzeiDatabase
import com.google.android.apps.muzei.room.contentUri
import com.google.android.apps.muzei.room.openArtworkInfo
import com.google.android.apps.muzei.settings.EffectsLockScreenOpen
import com.google.android.apps.muzei.settings.Prefs
import com.google.android.apps.muzei.shortcuts.ArtworkInfoShortcutController
import com.google.android.apps.muzei.sync.ProviderManager
import com.google.android.apps.muzei.theme.AppTheme
import com.google.android.apps.muzei.util.collectIn
import com.google.android.apps.muzei.util.constrain
import com.google.android.apps.muzei.util.getFlowOf
import com.google.android.apps.muzei.util.interpolate
import com.google.android.apps.muzei.wallpaper.LockscreenObserver
import com.google.android.apps.muzei.wallpaper.WallpaperAnalytics
import com.google.android.apps.muzei.wearable.WearableController
import com.google.android.apps.muzei.widget.WidgetUpdater
import com.google.firebase.Firebase
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.analytics
import com.google.firebase.analytics.logEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.saket.telephoto.zoomable.EnabledZoomGestures
import kotlin.time.Duration.Companion.milliseconds

class MuzeiWallpaperService : WallpaperService(), LifecycleOwner {

    companion object {
        private const val TEMPORARY_FOCUS_DURATION_MILLIS: Long = 3000
        private const val THREE_FINGER_TAP_INTERVAL_MS = 1000L
        private const val MAX_ARTWORK_SIZE = 110 // px
    }

    private val wallpaperLifecycle = LifecycleRegistry(this)
    private var unlockReceiver: BroadcastReceiver? = null

    override fun onCreateEngine(): Engine {
        return MuzeiWallpaperEngine()
    }

    @SuppressLint("InlinedApi", "WrongConstant")
    override fun onCreate() {
        super.onCreate()
        with(wallpaperLifecycle) {
            addObserver(WorkManagerInitializer.initializeObserver(this@MuzeiWallpaperService))
            addObserver(NotificationUpdater(this@MuzeiWallpaperService))
            addObserver(WearableController(this@MuzeiWallpaperService))
            addObserver(WidgetUpdater(this@MuzeiWallpaperService))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                addObserver(ArtworkInfoShortcutController(this@MuzeiWallpaperService))
            }
        }
        ProviderManager.getInstance(this).observe(this) { provider ->
            if (provider == null) {
                lifecycleScope.launch {
                    withContext(NonCancellable) {
                        ProviderManager.select(this@MuzeiWallpaperService, FEATURED_ART_AUTHORITY)
                    }
                }
            }
        }
        if (UserManagerCompat.isUserUnlocked(this)) {
            wallpaperLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        } else
            unlockReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    wallpaperLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
                    unregisterReceiver(this)
                    unlockReceiver = null
                }
            }
            ContextCompat.registerReceiver(
                this,
                unlockReceiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
    }

    override val lifecycle: Lifecycle = wallpaperLifecycle

    override fun onDestroy() {
        if (unlockReceiver != null) {
            unregisterReceiver(unlockReceiver)
        }
        wallpaperLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    inner class MuzeiWallpaperEngine
        : Engine(),
        SavedStateRegistryOwner,
        DefaultLifecycleObserver {

        private var displayCreationRequired = false
        private lateinit var virtualDisplay: VirtualDisplay
        private lateinit var presentation: Presentation
        private var currentArtworkColors: WallpaperColors? = null

        private var xOffset by mutableFloatStateOf(0.5f)

        private var zoom by mutableFloatStateOf(1f)

        private var isBlurred by mutableStateOf(true)

        private var onLockScreen by mutableStateOf(false)

        private var validDoubleTap: Boolean = false
        private var lastThreeFingerTap = 0L

        private val engineLifecycle = LifecycleRegistry(this)

        private val savedStateRegistryController = SavedStateRegistryController.create(this)

        private var doubleTapTimeout: Job? = null

        private val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                validDoubleTap = true // processed in onCommand/COMMAND_TAP

                doubleTapTimeout?.cancel()
                val timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
                doubleTapTimeout = lifecycleScope.launch {
                    delay(timeout.milliseconds)
                    validDoubleTap = false
                }
                return true
            }
        }
        private val gestureDetector: GestureDetector = GestureDetector(this@MuzeiWallpaperService,
                gestureListener)

        private var delayedBlur: Job? = null

        private val prefs = Prefs.getSharedPreferences(application)
        val blurAmount = prefs.getFlowOf(Prefs.PREF_BLUR_AMOUNT) { key ->
            getInt(key, Prefs.DEFAULT_BLUR)
        }.stateIn(
            engineLifecycle.coroutineScope,
            SharingStarted.WhileSubscribed(5000L),
            Prefs.DEFAULT_BLUR
        )
        val dimAmount = prefs.getFlowOf(Prefs.PREF_DIM_AMOUNT) { key ->
            getInt(key, Prefs.DEFAULT_MAX_DIM)
        }.stateIn(
            engineLifecycle.coroutineScope,
            SharingStarted.WhileSubscribed(5000L),
            Prefs.DEFAULT_MAX_DIM
        )
        val greyAmount = prefs.getFlowOf(Prefs.PREF_GREY_AMOUNT) { key ->
            getInt(key, Prefs.DEFAULT_GREY)
        }.stateIn(
            engineLifecycle.coroutineScope,
            SharingStarted.WhileSubscribed(5000L),
            Prefs.DEFAULT_GREY
        )
        val lockBlurAmount = prefs.getFlowOf(Prefs.PREF_LOCK_BLUR_AMOUNT) { key ->
            getInt(key, Prefs.DEFAULT_BLUR)
        }.stateIn(engineLifecycle.coroutineScope, SharingStarted.WhileSubscribed(5000L), 0)
        val lockDimAmount = prefs.getFlowOf(Prefs.PREF_LOCK_DIM_AMOUNT) { key ->
            getInt(key, Prefs.DEFAULT_MAX_DIM)
        }.stateIn(
            engineLifecycle.coroutineScope,
            SharingStarted.WhileSubscribed(5000L),
            Prefs.DEFAULT_MAX_DIM
        )
        val lockGreyAmount = prefs.getFlowOf(Prefs.PREF_LOCK_GREY_AMOUNT) { key ->
            getInt(key, Prefs.DEFAULT_GREY)
        }.stateIn(
            engineLifecycle.coroutineScope,
            SharingStarted.WhileSubscribed(5000L),
            Prefs.DEFAULT_GREY
        )

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super<Engine>.onCreate(surfaceHolder)

            savedStateRegistryController.performRestore(null)
            engineLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            engineLifecycle.addObserver(WallpaperAnalytics(this@MuzeiWallpaperService))
            engineLifecycle.addObserver(LockscreenObserver(this@MuzeiWallpaperService, this))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                lifecycleScope.launch {
                    repeatOnLifecycle(Lifecycle.State.STARTED) {
                        val database = MuzeiDatabase.getInstance(this@MuzeiWallpaperService)
                        database.artworkDao().getCurrentArtworkFlow()
                            .filterNotNull().collectLatest { artwork ->
                                updateCurrentArtwork(artwork)
                            }
                    }
                }
            }

            // Use the MuzeiWallpaperService's lifecycle to wait for the user to unlock
            wallpaperLifecycle.addObserver(this)
            setTouchEventsEnabled(true)
            setOffsetNotificationsEnabled(true)
            EffectsLockScreenOpen.collectIn(this) { isEffectsLockScreenOpen ->
                onLockScreen = isEffectsLockScreenOpen
            }
        }

        override val lifecycle: Lifecycle = engineLifecycle

        override val savedStateRegistry: SavedStateRegistry =
            savedStateRegistryController.savedStateRegistry

        override fun onStart(owner: LifecycleOwner) {
            // The MuzeiWallpaperService only gets to ON_START when the user is unlocked
            // At that point, we can proceed with the engine's lifecycle
            // In preview mode, we only move to ON_START to avoid analytics events.
            engineLifecycle.handleLifecycleEvent(if (isPreview)
                Lifecycle.Event.ON_START else Lifecycle.Event.ON_RESUME)
        }

        @RequiresApi(Build.VERSION_CODES.O_MR1)
        private suspend fun updateCurrentArtwork(artwork: Artwork) {
            val image = ImageLoader.decode(
                    contentResolver, artwork.contentUri,
                    MAX_ARTWORK_SIZE / 2) ?: return
            currentArtworkColors = withContext(Dispatchers.IO) {
                WallpaperColors.fromBitmap(image)
            }
            notifyColorsChanged()
        }

        @RequiresApi(Build.VERSION_CODES.O_MR1)
        override fun onComputeColors(): WallpaperColors? =
            currentArtworkColors ?: super.onComputeColors()

        override fun onSurfaceCreated(holder: SurfaceHolder?) {
            super.onSurfaceCreated(holder)
            displayCreationRequired = true
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            if (displayCreationRequired) {
                val displayManager = requireNotNull(getSystemService<DisplayManager>())
                virtualDisplay = displayManager.createVirtualDisplay(
                    "Muzei",
                    width,
                    height,
                    DisplayMetrics.DENSITY_DEFAULT,
                    holder.surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                )
                val composeView = ComposeView(this@MuzeiWallpaperService).apply {
                    setViewTreeLifecycleOwner(this@MuzeiWallpaperEngine)
                    setViewTreeSavedStateRegistryOwner(this@MuzeiWallpaperEngine)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_LOW
                    }
                    val database = MuzeiDatabase.getInstance(this@MuzeiWallpaperService)
                    val currentArtworkFlow = database.artworkDao().getCurrentArtworkFlow()
                        .filterNotNull()
                    setContent {
                        AppTheme(
                            dynamicColor = false
                        ) {
                            val currentArtwork by currentArtworkFlow.collectAsStateWithLifecycle(
                                null
                            )
                            val blurAmount by blurAmount.collectAsState()
                            val lockBlurAmount by lockBlurAmount.collectAsState()
                            val dimAmount by dimAmount.collectAsState()
                            val lockDimAmount by lockDimAmount.collectAsState()
                            val greyAmount by greyAmount.collectAsState()
                            val lockGreyAmount by lockGreyAmount.collectAsState()
                            ArtworkRenderer(
                                currentArtwork,
                                blurAmount = if (onLockScreen) lockBlurAmount else if (isBlurred) blurAmount else 0,
                                dimAmount = if (onLockScreen) lockDimAmount else if (isBlurred) dimAmount else 0,
                                greyAmount = if (onLockScreen) lockGreyAmount else if (isBlurred) greyAmount else 0,
                                zoom = zoom,
                                xOffset = xOffset,
                                gestures = EnabledZoomGestures.None,
                            )
                        }
                    }
                }
                presentation = Presentation(this@MuzeiWallpaperService, virtualDisplay.display)
                presentation.setContentView(composeView)
                presentation.show()
                displayCreationRequired = false
            } else {
                virtualDisplay.resize(width, height, DisplayMetrics.DENSITY_DEFAULT)
            }
        }

        override fun onDestroy() {
            wallpaperLifecycle.removeObserver(this)
            engineLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            presentation.dismiss()
            virtualDisplay.release()
            super<Engine>.onDestroy()
        }

        fun lockScreenVisibleChanged(isLockScreenVisible: Boolean) {
            if (!EffectsLockScreenOpen.value) {
                onLockScreen = isLockScreenVisible
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            if (visible) {
                presentation.show()
            } else {
                presentation.hide()
            }
        }

        override fun onOffsetsChanged(
                xOffset: Float,
                yOffset: Float,
                xOffsetStep: Float,
                yOffsetStep: Float,
                xPixelOffset: Int,
                yPixelOffset: Int
        ) {
            super.onOffsetsChanged(xOffset, yOffset, xOffsetStep, yOffsetStep, xPixelOffset,
                    yPixelOffset)
            this.xOffset = xOffset
        }

        override fun onZoomChanged(zoom: Float) {
            super.onZoomChanged(zoom)
            this.zoom = interpolate(1f, 1.1f, 1 - zoom.constrain(0f, 1f))
        }

        override fun onCommand(
                action: String?,
                x: Int,
                y: Int,
                z: Int,
                extras: Bundle?,
                resultRequested: Boolean
        ): Bundle? {
            // validDoubleTap previously set in the gesture listener
            if (WallpaperManager.COMMAND_TAP == action && validDoubleTap) {
                val prefs = Prefs.getSharedPreferences(this@MuzeiWallpaperService)
                val doubleTapValue = prefs.getString(Prefs.PREF_DOUBLE_TAP,
                        null) ?: Prefs.PREF_TAP_ACTION_TEMP
                triggerTapAction(doubleTapValue, "gesture_double_tap")
                // Reset the flag
                validDoubleTap = false
            }
            return super.onCommand(action, x, y, z, extras, resultRequested)
        }

        private fun triggerTapAction(action: String, type: String) {
            when (action) {
                Prefs.PREF_TAP_ACTION_TEMP -> {
                    Firebase.analytics.logEvent("temp_disable_effects") {
                        param(FirebaseAnalytics.Param.CONTENT_TYPE, type)
                    }
                    // Temporarily toggle focused/blurred
                    isBlurred = false
                    // Schedule a re-blur
                    delayedBlur()
                }
                Prefs.PREF_TAP_ACTION_NEXT -> {
                    lifecycleScope.launch {
                        withContext(NonCancellable) {
                            Firebase.analytics.logEvent("next_artwork") {
                                param(FirebaseAnalytics.Param.CONTENT_TYPE, type)
                            }
                            ProviderManager.getInstance(this@MuzeiWallpaperService).nextArtwork()
                        }
                    }
                }
                Prefs.PREF_TAP_ACTION_VIEW_DETAILS -> {
                    lifecycleScope.launch {
                        withContext(NonCancellable) {
                            val artwork = MuzeiDatabase
                                .getInstance(this@MuzeiWallpaperService)
                                .artworkDao()
                                .getCurrentArtwork()
                            artwork?.run {
                                Firebase.analytics.logEvent("artwork_info_open") {
                                    param(FirebaseAnalytics.Param.CONTENT_TYPE, type)
                                }
                                openArtworkInfo(this@MuzeiWallpaperService)
                            }
                        }
                    }
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            super.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            // Delay blur from temporary refocus while touching the screen
            delayedBlur()
            // See if there was a valid three finger tap
            val now = SystemClock.elapsedRealtime()
            val timeSinceLastThreeFingerTap = now - lastThreeFingerTap
            if (event.pointerCount == 3
                && timeSinceLastThreeFingerTap > THREE_FINGER_TAP_INTERVAL_MS) {
                lastThreeFingerTap = now
                val prefs = Prefs.getSharedPreferences(this@MuzeiWallpaperService)
                val threeFingerTapValue = prefs.getString(Prefs.PREF_THREE_FINGER_TAP,
                        null) ?: Prefs.PREF_TAP_ACTION_NONE

                triggerTapAction(threeFingerTapValue, "gesture_three_finger")
            }
        }

        private fun cancelDelayedBlur() {
            delayedBlur?.cancel()
        }

        private fun delayedBlur() {
            if (isBlurred) {
                return
            }

            cancelDelayedBlur()
            delayedBlur = lifecycleScope.launch {
                delay(TEMPORARY_FOCUS_DURATION_MILLIS.milliseconds)
                isBlurred = true
            }
        }
    }
}