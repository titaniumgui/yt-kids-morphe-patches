package app.kidsfilter.extension;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * "Allow this channel" / "Remove channel" button, added programmatically next to the app's
 * channel curation button (watch screen) or into the channel page header row.
 */
final class AllowButton extends TextView {

    private static final int COLOR_ALLOW = Color.parseColor("#2E7D32");
    private static final int COLOR_REMOVE = Color.parseColor("#C62828");

    private static WeakReference<AllowButton> watchButton = new WeakReference<>(null);

    /** True for the watch screen button (channel comes from the current video). */
    private final boolean watchScreen;
    private String channelId;
    private String channelName;

    private AllowButton(Context context, boolean watchScreen) {
        super(context);
        this.watchScreen = watchScreen;
        setAllCaps(false);
        setSingleLine(true);
        setGravity(Gravity.CENTER);
        setTextColor(Color.WHITE);
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        int horizontal = dp(context, 12);
        int vertical = dp(context, 6);
        setPadding(horizontal, vertical, horizontal, vertical);
        setClickable(true);
        setFocusable(true);
        setOnClickListener(v -> onClicked());
        setVisibility(View.GONE);
    }

    // region Attach

    static void attachToWatchScreen(View root, View channelButton) {
        View anchor = channelButton;
        if (anchor == null && root != null) {
            int id = root.getResources().getIdentifier(
                    "parent_curation_header_button", "id", root.getContext().getPackageName());
            if (id != 0) anchor = root.findViewById(id);
        }
        if (anchor == null) {
            KidsFilter.log("watch button: no anchor view found");
            return;
        }
        ViewParent parent = anchor.getParent();
        if (!(parent instanceof ViewGroup)) {
            KidsFilter.log("watch button: anchor has no parent");
            return;
        }
        ViewGroup group = (ViewGroup) parent;
        AllowButton button = findIn(group);
        if (button == null) {
            button = new AllowButton(group.getContext(), true);
            int index = group.indexOfChild(anchor) + 1;
            group.addView(button, Math.min(Math.max(index, 0), group.getChildCount()),
                    layoutParams(group));
            KidsFilter.log("watch button: added to " + group.getClass().getName());
        }
        watchButton = new WeakReference<>(button);
        button.bind(KidsFilter.currentChannelId, KidsFilter.currentChannelName);
    }

    static void bindChannelHeader(View container, String channelId, String channelName) {
        if (!(container instanceof ViewGroup)) {
            KidsFilter.log("header button: container is not a ViewGroup");
            return;
        }
        ViewGroup group = (ViewGroup) container;
        AllowButton button = findIn(group);
        if (button == null) {
            button = new AllowButton(group.getContext(), false);
            group.addView(button, layoutParams(group));
            KidsFilter.log("header button: added to " + group.getClass().getName());
        }
        button.bind(channelId, channelName);
    }

    static void refreshWatchButton() {
        AllowButton button = watchButton.get();
        if (button != null) {
            button.bind(KidsFilter.currentChannelId, KidsFilter.currentChannelName);
        }
    }

    private static AllowButton findIn(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof AllowButton) return (AllowButton) child;
        }
        return null;
    }

    private static ViewGroup.LayoutParams layoutParams(ViewGroup group) {
        int margin = dp(group.getContext(), 8);
        if (group instanceof LinearLayout) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.gravity = Gravity.CENTER_VERTICAL;
            params.setMarginStart(margin);
            params.setMarginEnd(margin);
            return params;
        }
        ViewGroup.MarginLayoutParams params = new ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMarginStart(margin);
        return params;
    }

    // endregion

    private void bind(String channelId, String channelName) {
        this.channelId = channelId;
        this.channelName = channelName;
        if (TextUtils.isEmpty(channelId)) {
            setVisibility(View.GONE);
            return;
        }
        boolean allowed = KidsFilter.isChannelAllowed(channelId);
        setText(allowed ? "Remove channel" : "Allow this channel");
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(getContext(), 16));
        background.setColor(allowed ? COLOR_REMOVE : COLOR_ALLOW);
        setBackground(background);
        setVisibility(View.VISIBLE);
    }

    private void onClicked() {
        final String id = channelId;
        final String name = channelName;
        if (TextUtils.isEmpty(id)) return;
        KidsFilter.log("button: clicked for channel=" + id + " watchScreen=" + watchScreen);
        KidsFilter.runGated(getContext(), () -> {
            if (KidsFilter.isChannelAllowed(id)) {
                KidsFilter.removeChannel(id);
                KidsFilter.toast("Channel removed");
            } else {
                KidsFilter.allowChannel(id, name);
                KidsFilter.toast("Channel allowed");
            }
            bind(id, name);
            if (watchScreen) {
                KidsFilter.refreshWatchButton();
            }
        });
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
