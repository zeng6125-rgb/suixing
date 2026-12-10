package com.suixing.agent.ui

import android.os.Build
import androidx.lifecycle.Lifecycle
import com.suixing.agent.ui.onboarding.shouldAnimateOnboardingTransition
import com.suixing.agent.ui.onboarding.shouldRunProviderConnectPulse
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingPerfPolicyTest {

    @Test
    fun `shouldEnableOnboardingBlur disables blur below API 31 regardless of ram tier`() {
        assertFalse(shouldEnableOnboardingBlur(sdkInt = Build.VERSION_CODES.O, isLowRamDevice = false))
        assertFalse(shouldEnableOnboardingBlur(sdkInt = Build.VERSION_CODES.R, isLowRamDevice = false))
        assertFalse(shouldEnableOnboardingBlur(sdkInt = Build.VERSION_CODES.R, isLowRamDevice = true))
    }

    @Test
    fun `shouldEnableOnboardingBlur enables blur on API 31+ only when not low-ram`() {
        assertTrue(shouldEnableOnboardingBlur(sdkInt = Build.VERSION_CODES.S, isLowRamDevice = false))
        assertTrue(shouldEnableOnboardingBlur(sdkInt = Build.VERSION_CODES.TIRAMISU, isLowRamDevice = false))
        assertFalse(shouldEnableOnboardingBlur(sdkInt = Build.VERSION_CODES.S, isLowRamDevice = true))
        assertFalse(shouldEnableOnboardingBlur(sdkInt = Build.VERSION_CODES.TIRAMISU, isLowRamDevice = true))
    }

    @Test
    fun `shouldAnimateOnboardingTransition runs only when lifecycle is at least STARTED`() {
        assertFalse(shouldAnimateOnboardingTransition(Lifecycle.State.DESTROYED))
        assertFalse(shouldAnimateOnboardingTransition(Lifecycle.State.INITIALIZED))
        assertFalse(shouldAnimateOnboardingTransition(Lifecycle.State.CREATED))
        assertTrue(shouldAnimateOnboardingTransition(Lifecycle.State.STARTED))
        assertTrue(shouldAnimateOnboardingTransition(Lifecycle.State.RESUMED))
    }

    @Test
    fun `shouldRunProviderConnectPulse requires both active testing and STARTED lifecycle`() {
        for (state in Lifecycle.State.entries) {
            assertFalse(shouldRunProviderConnectPulse(testing = false, lifecycleState = state))
        }
        assertFalse(shouldRunProviderConnectPulse(testing = true, lifecycleState = Lifecycle.State.DESTROYED))
        assertFalse(shouldRunProviderConnectPulse(testing = true, lifecycleState = Lifecycle.State.INITIALIZED))
        assertFalse(shouldRunProviderConnectPulse(testing = true, lifecycleState = Lifecycle.State.CREATED))
        assertTrue(shouldRunProviderConnectPulse(testing = true, lifecycleState = Lifecycle.State.STARTED))
        assertTrue(shouldRunProviderConnectPulse(testing = true, lifecycleState = Lifecycle.State.RESUMED))
    }
}
