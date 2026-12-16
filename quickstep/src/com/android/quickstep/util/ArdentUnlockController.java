/*
 * Copyright (C) 2026 The Ardent Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.quickstep.util;

import static com.android.launcher3.anim.AnimatorListeners.forEndCallback;
import static com.android.launcher3.util.Executors.MAIN_EXECUTOR;

import android.animation.AnimatorSet;
import android.graphics.Rect;

import androidx.annotation.Nullable;

import com.android.launcher3.Launcher;
import com.android.launcher3.LauncherState;
import com.android.systemui.shared.system.smartspace.ILauncherUnlockAnimationController;

/**
 * Lets System UI hand the unlock animation to the launcher (in-window unlock),
 * which then plays the ArdentOS zoom-settle animation on the home screen items.
 * Binder calls arrive off the main thread, so everything is posted to it.
 */
public class ArdentUnlockController extends ILauncherUnlockAnimationController.Stub {

    private final Launcher mLauncher;
    @Nullable private ArdentUnlockAnim mPrepared;
    @Nullable private AnimatorSet mRunning;

    public ArdentUnlockController(Launcher launcher) {
        mLauncher = launcher;
    }

    @Override
    public void prepareForUnlock(boolean animateSmartspace, Rect lockscreenSmartspaceBounds,
            int selectedPage) {
        MAIN_EXECUTOR.execute(() -> {
            finishNow();
            if (canAnimate()) {
                mPrepared = new ArdentUnlockAnim(mLauncher, true /* inWindow */);
            }
        });
    }

    @Override
    public void playUnlockAnimation(boolean unlocked, long duration, long startDelay) {
        MAIN_EXECUTOR.execute(() -> {
            if (!unlocked || mPrepared == null) {
                finishNow();
                return;
            }
            AnimatorSet set = mPrepared.getAnimators();
            mPrepared = null;
            set.setStartDelay(Math.max(0, startDelay));
            set.addListener(forEndCallback(() -> {
                if (mRunning == set) {
                    mRunning = null;
                }
            }));
            mRunning = set;
            set.start();
        });
    }

    @Override
    public void setUnlockAmount(float amount, boolean forceIfAnimating) {
        MAIN_EXECUTOR.execute(() -> {
            if (amount < 1f) {
                return;
            }
            if (mRunning != null && !forceIfAnimating) {
                return;
            }
            finishNow();
        });
    }

    @Override
    public void setSmartspaceSelectedPage(int selectedPage) {
    }

    @Override
    public void setSmartspaceVisibility(int visibility) {
    }

    @Override
    public void dispatchSmartspaceStateToSysui() {
    }

    /** Ends any running or prepared animation, leaving the home screen fully visible. */
    private void finishNow() {
        if (mRunning != null) {
            AnimatorSet running = mRunning;
            mRunning = null;
            running.end();
        }
        if (mPrepared != null) {
            ArdentUnlockAnim prepared = mPrepared;
            mPrepared = null;
            prepared.restore();
        }
    }

    private boolean canAnimate() {
        return mLauncher.isInState(LauncherState.NORMAL)
                && !mLauncher.getDeviceProfile().isVerticalBarLayout();
    }
}
