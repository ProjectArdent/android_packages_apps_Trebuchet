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

import static com.android.launcher3.LauncherState.BACKGROUND_APP;
import static com.android.launcher3.LauncherState.NORMAL;
import static com.android.launcher3.anim.AnimatorListeners.forEndCallback;
import static com.android.launcher3.states.StateAnimationConfig.SKIP_DEPTH_CONTROLLER;
import static com.android.launcher3.states.StateAnimationConfig.SKIP_OVERVIEW;
import static com.android.launcher3.states.StateAnimationConfig.SKIP_SCRIM;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.graphics.Matrix;
import android.util.FloatProperty;
import android.view.View;
import android.view.ViewGroup;

import com.android.app.animation.Interpolators;
import com.android.launcher3.CellLayout;
import com.android.launcher3.DeviceProfile;
import com.android.launcher3.Hotseat;
import com.android.launcher3.Launcher;
import com.android.launcher3.Workspace;
import com.android.launcher3.anim.PendingAnimation;
import com.android.launcher3.anim.SpringAnimationBuilder;
import com.android.launcher3.celllayout.CellLayoutLayoutParams;
import com.android.launcher3.statehandlers.DepthController;
import com.android.launcher3.states.StateAnimationConfig;
import com.android.launcher3.uioverrides.QuickstepLauncher;
import com.android.quickstep.views.RecentsView;

import java.util.ArrayList;

/**
 * ArdentOS unlock: the home screen starts zoomed in and every item springs back
 * into its place, row by row from the top, with a small settle at the end.
 *
 * Tunable live (read on every unlock):
 *   persist.ardent.unlock.stiffness   (default 250)
 *   persist.ardent.unlock.damping     (default 0.7)
 *   persist.ardent.unlock.row_delay   (ms, default 50)
 *   persist.ardent.unlock.start_scale (default 2.5)
 *   persist.ardent.unlock.pivot_y     (fraction of screen height, default 0.25)
 */
public class ArdentUnlockAnim {

    private static final int FADE_MS = 120;
    private static final int SCRIM_MS = 350;

    private final float mStartScale;
    private final float mStiffness;
    private final float mDampingRatio;
    private final int mRowDelayMs;

    private final AnimatorSet mAnimators = new AnimatorSet();
    private final ArrayList<Runnable> mRestore = new ArrayList<>();
    private final int[] mRootLoc = new int[2];
    private final int[] mLoc = new int[2];
    private final float mPivotX;
    private final float mPivotY;

    private static final class Item {
        final View view;
        final float pivotX;
        final float pivotY;
        final float startScale;
        final Matrix matrix = new Matrix();
        float progress;

        Item(View view, float pivotX, float pivotY, float startScale) {
            this.view = view;
            this.pivotX = pivotX;
            this.pivotY = pivotY;
            this.startScale = startScale;
        }
    }

    // Draws the view scaled around the shared pivot without touching its own
    // translation/scale properties, which launcher uses for drag and reorder.
    private static final FloatProperty<Item> PROGRESS = new FloatProperty<Item>("ardentUnlock") {
        @Override
        public void setValue(Item item, float q) {
            item.progress = q;
            float s = 1f + (item.startScale - 1f) * (1f - q);
            item.matrix.setScale(s, s, item.pivotX, item.pivotY);
            item.view.setAnimationMatrix(item.matrix);
        }

        @Override
        public Float get(Item item) {
            return item.progress;
        }
    };

    public ArdentUnlockAnim(Launcher launcher) {
        this(launcher, false);
    }

    /**
     * @param inWindow true when System UI drives the unlock (in-window launcher animation):
     *                 only the items are animated, launcher state/depth/scrims are left alone.
     */
    public ArdentUnlockAnim(Launcher launcher, boolean inWindow) {
        mStiffness = clamp(prop("persist.ardent.unlock.stiffness", 250f), 50f, 3000f);
        mDampingRatio = clamp(prop("persist.ardent.unlock.damping", 0.7f), 0.2f, 1f);
        mRowDelayMs = (int) clamp(prop("persist.ardent.unlock.row_delay", 50f), 0f, 200f);
        mStartScale = clamp(prop("persist.ardent.unlock.start_scale", 2.5f), 1f, 5f);
        float pivotYFraction = clamp(prop("persist.ardent.unlock.pivot_y", 0.25f), 0f, 1f);

        if (!inWindow) {
            prepareToAnimate(launcher);
        }

        View root = launcher.getDragLayer();
        root.getLocationOnScreen(mRootLoc);
        mPivotX = root.getWidth() / 2f;
        mPivotY = root.getHeight() * pivotYFraction;

        DeviceProfile grid = launcher.getDeviceProfile();
        Workspace<?> workspace = launcher.getWorkspace();
        Hotseat hotseat = launcher.getHotseat();
        workspace.setAlpha(1f);
        hotseat.setAlpha(1f);

        disableClipping(workspace);
        disableClipping(hotseat);
        disableClipping(hotseat.getShortcutsAndWidgets());

        workspace.forEachVisiblePage(page -> {
            CellLayout cellLayout = (CellLayout) page;
            disableClipping(cellLayout);
            ViewGroup items = cellLayout.getShortcutsAndWidgets();
            disableClipping(items);
            for (int i = 0; i < items.getChildCount(); i++) {
                View child = items.getChildAt(i);
                CellLayoutLayoutParams lp = (CellLayoutLayoutParams) child.getLayoutParams();
                addItem(child, lp.getCellY());
            }
        });

        ViewGroup hotseatIcons = hotseat.getShortcutsAndWidgets();
        for (int i = 0; i < hotseatIcons.getChildCount(); i++) {
            addItem(hotseatIcons.getChildAt(i), grid.inv.numRows);
        }
        View qsb = hotseat.getQsb();
        if (qsb != null) {
            addItem(qsb, grid.inv.numRows + 1);
        }

        mAnimators.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                restore();
            }
        });

        if (inWindow) {
            return;
        }

        launcher.pauseExpensiveViewUpdates();
        mAnimators.addListener(forEndCallback(launcher::resumeExpensiveViewUpdates));

        if (launcher instanceof QuickstepLauncher) {
            PendingAnimation depthBuilder = new PendingAnimation(SCRIM_MS);
            DepthController depth = ((QuickstepLauncher) launcher).getDepthController();
            depth.setStateWithAnimation(NORMAL, new StateAnimationConfig(), depthBuilder);
            mAnimators.play(depthBuilder.buildAnim());
        }
        mAnimators.play(launcher.getRootView().getSysUiScrim().getSysUIMultiplier()
                .animateToValue(0f, 1f).setDuration(SCRIM_MS));
    }

    private static float prop(String key, float def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class, String.class)
                    .invoke(null, key, "");
            return (v == null || v.isEmpty()) ? def : Float.parseFloat(v.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private void disableClipping(ViewGroup group) {
        final boolean clipChildren = group.getClipChildren();
        final boolean clipToPadding = group.getClipToPadding();
        group.setClipChildren(false);
        group.setClipToPadding(false);
        mRestore.add(() -> {
            group.setClipChildren(clipChildren);
            group.setClipToPadding(clipToPadding);
        });
    }

    private void addItem(View v, int row) {
        if (v.getVisibility() != View.VISIBLE || v.getWidth() == 0) {
            return;
        }
        v.getLocationOnScreen(mLoc);
        Item item = new Item(v,
                mPivotX - (mLoc[0] - mRootLoc[0]),
                mPivotY - (mLoc[1] - mRootLoc[1]),
                mStartScale);
        PROGRESS.setValue(item, 0f);
        v.setAlpha(0f);

        long delay = (long) row * mRowDelayMs;

        ValueAnimator spring = new SpringAnimationBuilder(v.getContext())
                .setStiffness(mStiffness)
                .setDampingRatio(mDampingRatio)
                .setMinimumVisibleChange(0.002f)
                .setStartValue(0f)
                .setEndValue(1f)
                .build(item, PROGRESS);
        spring.setStartDelay(delay);
        mAnimators.play(spring);

        ObjectAnimator alpha = ObjectAnimator.ofFloat(v, View.ALPHA, 0f, 1f);
        alpha.setInterpolator(Interpolators.LINEAR);
        alpha.setDuration(FADE_MS);
        alpha.setStartDelay(delay);
        mAnimators.play(alpha);

        mRestore.add(() -> {
            v.setAnimationMatrix(null);
            v.setAlpha(1f);
        });
    }

    private void prepareToAnimate(Launcher launcher) {
        StateAnimationConfig config = new StateAnimationConfig();
        config.animFlags = SKIP_OVERVIEW | SKIP_DEPTH_CONTROLLER | SKIP_SCRIM;
        config.duration = 0;
        launcher.getStateManager().createAtomicAnimation(BACKGROUND_APP, NORMAL, config).start();
        launcher.<RecentsView>getOverviewPanel().forceFinishScroller();
    }

    /** Puts every item back to its normal state without animating. */
    public void restore() {
        for (Runnable r : mRestore) {
            r.run();
        }
        mRestore.clear();
    }

    public AnimatorSet getAnimators() {
        return mAnimators;
    }
}
