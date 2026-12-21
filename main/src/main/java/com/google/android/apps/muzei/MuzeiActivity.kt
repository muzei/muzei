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

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentTransaction
import androidx.fragment.app.commit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import com.google.android.apps.muzei.notifications.NotificationSettingsDialogFragment
import com.google.android.apps.muzei.render.ArtworkRenderer
import com.google.android.apps.muzei.render.MuzeiBlurRenderer
import com.google.android.apps.muzei.room.MuzeiDatabase
import com.google.android.apps.muzei.settings.EffectsFragment
import com.google.android.apps.muzei.settings.EffectsLockScreenOpen
import com.google.android.apps.muzei.settings.Prefs
import com.google.android.apps.muzei.theme.AppTheme
import com.google.android.apps.muzei.util.collectIn
import com.google.android.apps.muzei.util.getFlowOf
import com.google.android.apps.muzei.wallpaper.WallpaperActiveState
import com.google.android.apps.muzei.wallpaper.initializeWallpaperActiveState
import com.google.firebase.Firebase
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.analytics
import com.google.firebase.analytics.logEvent
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import me.saket.telephoto.zoomable.EnabledZoomGestures
import net.nurik.roman.muzei.BuildConfig
import net.nurik.roman.muzei.R
import net.nurik.roman.muzei.databinding.MuzeiActivityBinding

private const val PREVIEW_MODE = "android.service.wallpaper.PREVIEW_MODE"
val Activity.isPreviewMode get() = intent?.extras?.getBoolean(PREVIEW_MODE) == true

class MuzeiActivity : AppCompatActivity() {
    private lateinit var binding: MuzeiActivityBinding
    private var fadeIn = false
    private var renderLocally by mutableStateOf(false)
    private val viewModel : MuzeiActivityViewModel by viewModels()

    private val currentFragment: Fragment
        get() {
            val sp = PreferenceManager.getDefaultSharedPreferences(this)
            val seenTutorial = sp.getBoolean(TutorialFragment.PREF_SEEN_TUTORIAL, false)
            return when {
                WallpaperActiveState.value && seenTutorial -> {
                    // The wallpaper is active and they've seen the tutorial
                    Firebase.analytics.logEvent(FirebaseAnalytics.Event.SCREEN_VIEW) {
                        param(FirebaseAnalytics.Param.SCREEN_NAME, "Main")
                        param(FirebaseAnalytics.Param.SCREEN_CLASS,
                                MainFragment::class.java.simpleName)
                    }
                    MainFragment()
                }
                WallpaperActiveState.value && !seenTutorial -> {
                    // They need to see the tutorial after activating Muzei for the first time
                    Firebase.analytics.logEvent(FirebaseAnalytics.Event.SCREEN_VIEW) {
                        param(FirebaseAnalytics.Param.SCREEN_NAME, "Tutorial")
                        param(FirebaseAnalytics.Param.SCREEN_CLASS,
                                TutorialFragment::class.java.simpleName)
                    }
                    TutorialFragment()
                }
                isPreviewMode -> {
                    // We're previewing the wallpaper and want to adjust its settings
                    Firebase.analytics.logEvent(FirebaseAnalytics.Event.SCREEN_VIEW) {
                        param(FirebaseAnalytics.Param.SCREEN_NAME, "Effects")
                        param(FirebaseAnalytics.Param.SCREEN_CLASS,
                                EffectsFragment::class.java.simpleName)
                    }
                    EffectsFragment()
                }
                else -> {
                    // Show the intro fragment to have them activate Muzei
                    Firebase.analytics.logEvent(FirebaseAnalytics.Event.SCREEN_VIEW) {
                        param(FirebaseAnalytics.Param.SCREEN_NAME, "Intro")
                        param(FirebaseAnalytics.Param.SCREEN_CLASS,
                                IntroFragment::class.java.simpleName)
                    }
                    IntroFragment()
                }
            }.also {
                renderLocally = it is EffectsFragment
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (MissingResourcesDialogFragment.showDialogIfNeeded(this)) {
            return
        }
        binding = MuzeiActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Firebase.analytics.setUserProperty("device_type", BuildConfig.DEVICE_TYPE)

        @Suppress("DEPRECATION")
        binding.container.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)

        if (savedInstanceState == null) {
            initializeWallpaperActiveState(this)
            fadeIn = true
        }

        binding.localRenderer.setContent {
            AppTheme(
                dynamicColor = false
            ) {
                if (renderLocally) {
                    val currentArtwork by viewModel.currentArtwork.collectAsState()
                    val isEffectsLockScreenOpen by EffectsLockScreenOpen.collectAsState()
                    val blurAmount by viewModel.blurAmount.collectAsState()
                    val lockBlurAmount by viewModel.lockBlurAmount.collectAsState()
                    val dimAmount by viewModel.dimAmount.collectAsState()
                    val lockDimAmount by viewModel.lockDimAmount.collectAsState()
                    val greyAmount by viewModel.greyAmount.collectAsState()
                    val lockGreyAmount by viewModel.lockGreyAmount.collectAsState()
                    ArtworkRenderer(
                        currentArtwork = currentArtwork,
                        modifier = Modifier.fillMaxSize(),
                        blurAmount = if (isEffectsLockScreenOpen) lockBlurAmount else blurAmount,
                        dimAmount = if (isEffectsLockScreenOpen) lockDimAmount else dimAmount,
                        greyAmount = if (isEffectsLockScreenOpen) lockGreyAmount else greyAmount,
                        gestures = EnabledZoomGestures.None,
                    )
                }
            }
        }

        WallpaperActiveState.collectIn(this) {
            val fragment = currentFragment
            val oldFragment = binding.container.getFragment<Fragment?>()
            if (!fragment::class.java.isInstance(oldFragment)) {
                // Only replace the Fragment if there was a change
                supportFragmentManager.commit {
                    setReorderingAllowed(true)
                    replace(R.id.container, fragment)
                    setPrimaryNavigationFragment(fragment).apply {
                        if (oldFragment != null) {
                            setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                        }
                    }
                }
            }
        }

        viewModel.onSeenTutorial.collectIn(this) {
            val fragment = currentFragment
            if (!fragment::class.java.isInstance(binding.container.getFragment())) {
                // Only replace the Fragment if there was a change
                supportFragmentManager.commit {
                    setReorderingAllowed(true)
                    replace(R.id.container, fragment)
                    setPrimaryNavigationFragment(fragment)
                    setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                }
            }
        }
        if (intent?.hasCategory(Notification.INTENT_CATEGORY_NOTIFICATION_PREFERENCES) == true) {
            Firebase.analytics.logEvent("notification_settings_open") {
                param(FirebaseAnalytics.Param.CONTENT_TYPE, "intent")
            }
            NotificationSettingsDialogFragment.showSettings(this,
                    supportFragmentManager)
        }
    }

    override fun onPostResume() {
        super.onPostResume()

        if (fadeIn) {
            // Note: normally should use window animations for this, but there's a bug
            // on Samsung devices where the wallpaper is animated along with the window for
            // windows showing the wallpaper (the wallpaper _should_ be static, not part of
            // the animation).
            window.decorView.run {
                alpha = 0f
                animate().cancel()
                animate().setStartDelay(500).alpha(1f).duration = 300
            }

            fadeIn = false
        }
    }
}

class MuzeiActivityViewModel(application: Application): AndroidViewModel(application) {
    private val sp: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(application)

    val onSeenTutorial = sp.getFlowOf(TutorialFragment.PREF_SEEN_TUTORIAL) { key ->
        getBoolean(key, false)
    }

    private val database = MuzeiDatabase.getInstance(application)

    val currentArtwork = database.artworkDao().getCurrentArtworkFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), null)

    private val prefs = Prefs.getSharedPreferences(application)
    val blurAmount = prefs.getFlowOf(Prefs.PREF_BLUR_AMOUNT) { key ->
        getInt(key, MuzeiBlurRenderer.DEFAULT_BLUR)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), 800)
    val dimAmount = prefs.getFlowOf(Prefs.PREF_DIM_AMOUNT) { key ->
        getInt(key, MuzeiBlurRenderer.DEFAULT_MAX_DIM)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000L),
        MuzeiBlurRenderer.DEFAULT_MAX_DIM
    )
    val greyAmount = prefs.getFlowOf(Prefs.PREF_GREY_AMOUNT) { key ->
        getInt(key, MuzeiBlurRenderer.DEFAULT_GREY)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), MuzeiBlurRenderer.DEFAULT_GREY)
    val lockBlurAmount = prefs.getFlowOf(Prefs.PREF_LOCK_BLUR_AMOUNT) { key ->
        getInt(key, MuzeiBlurRenderer.DEFAULT_BLUR)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), 0)
    val lockDimAmount = prefs.getFlowOf(Prefs.PREF_LOCK_DIM_AMOUNT) { key ->
        getInt(key, MuzeiBlurRenderer.DEFAULT_MAX_DIM)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000L),
        MuzeiBlurRenderer.DEFAULT_MAX_DIM
    )
    val lockGreyAmount = prefs.getFlowOf(Prefs.PREF_LOCK_GREY_AMOUNT) { key ->
        getInt(key, MuzeiBlurRenderer.DEFAULT_GREY)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), MuzeiBlurRenderer.DEFAULT_GREY)
}