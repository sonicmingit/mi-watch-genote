package cn.sonic.watchnote;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

abstract class WatchActivity extends Activity {
    private static final int BACKGROUND = 0xff08090b;
    private static final int MUTED = 0xffb9c0ca;
    private static final int PANEL = 0xff20232a;
    private static final int ACCENT = 0xffd5332b;

    final LinearLayout page(String heading) {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(ScrollView.OVER_SCROLL_NEVER);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(30), dp(26), dp(30), dp(32));
        scroll.addView(panel, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        TextView title = text(panel, heading, 18, false, 0);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        return panel;
    }

    final TextView text(LinearLayout panel, String label, int size, boolean muted, int top) {
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextColor(muted ? MUTED : Color.WHITE);
        text.setTextSize(size);
        text.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams item = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        item.topMargin = dp(top);
        panel.addView(text, item);
        return text;
    }

    final Button button(String label, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(13);
        button.setTextColor(Color.WHITE);
        button.setMinimumHeight(dp(44));
        button.setMinHeight(dp(44));
        button.setMinimumWidth(dp(44));
        button.setPadding(dp(7), 0, dp(7), 0);
        button.setStateListAnimator(null);
        button.setFilterTouchesWhenObscured(true);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(22));
        shape.setColor(primary ? ACCENT : PANEL);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x45ffffff), shape, null));
        button.setOnClickListener(view -> click.run());
        return button;
    }

    final void addAction(LinearLayout panel, Button action, int top) {
        LinearLayout.LayoutParams item = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        item.topMargin = dp(top);
        panel.addView(action, item);
    }

    final void addChoices(LinearLayout panel, Button secondary, Button primary) {
        LinearLayout row = new LinearLayout(this);
        LinearLayout.LayoutParams container = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        container.topMargin = dp(11);
        panel.addView(row, container);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        left.rightMargin = dp(8);
        row.addView(secondary, left);
        row.addView(primary, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    }

    final int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}
