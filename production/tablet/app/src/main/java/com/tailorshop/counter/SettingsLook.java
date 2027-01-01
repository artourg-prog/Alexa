package com.tailorshop.counter;   // the only line to change when you copy this file

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The shop's one Settings look, taken from Active Orders 49: black, gold and silver; on the BOOX a white page
 * with black words and frames, because a black page leaves shadows on e-ink.
 * Looks only: what a row, button or tick does stays in the app. Every method adds its view to the parent and returns it.
 * Copy the file whole. A change is made in 24ht-active-orders, shared/settings-look, and copied again.
 */
public final class SettingsLook {
    private static final int[] PRESSED = {android.R.attr.state_pressed}, OFF = {-android.R.attr.state_enabled}, ANY = {};

    public final int background, heading, text, strong, faint, line, tile, button;
    private final boolean paper;
    private final Context context;

    /** @param blackAndWhite true on the BOOX */
    public SettingsLook(Context context, boolean blackAndWhite) {
        this.context = context;
        paper = blackAndWhite;
        background = paper ? 0xFFFFFFFF : 0xFF000000;
        strong = paper ? 0xFF000000 : 0xFFFFFFFF;     // the few words that matter most: the version, an answer
        text = paper ? 0xFF000000 : 0xFFCCCCCC;       // silver
        heading = paper ? 0xFF000000 : 0xFFFADDA3;    // gold
        faint = paper ? 0xFF666666 : 0xFF888888;      // hints, and what can't be tapped now
        line = paper ? 0xFF000000 : 0xFF977846;       // dark gold edge
        tile = paper ? 0xFFFFFFFF : 0xFF191919;
        button = paper ? 0xFFFFFFFF : 0xFF5A595B;
    }

    /** The scrolling page; give its parent, {@code (View) page.getParent()}, to setContentView. */
    public LinearLayout page() {
        LinearLayout page = new LinearLayout(context);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(12), dp(20), dp(32));
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(background);
        if (paper) {   // nothing that moves or fades on e-ink
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            scroll.setVerticalFadingEdgeEnabled(false);
        }
        scroll.addView(page);
        return page;
    }

    /** "Settings", or the name of the page. */
    public TextView title(ViewGroup parent, String words) {
        return words(parent, words, 26, heading, 18);
    }

    /** "Version 49", right under the title of the first page. */
    public TextView version(ViewGroup parent, String words) {
        TextView view = words(parent, words, 20, strong, 0);
        view.setPadding(0, 0, 0, dp(16));
        return view;
    }

    /** A header inside a page. */
    public TextView section(ViewGroup parent, String words) {
        return words(parent, words, 20, heading, 18);
    }

    public TextView note(ViewGroup parent, String words) {
        return words(parent, words, 16, text, 4);
    }

    /** An answer or a result: "Sent.", "Wrong key." */
    public TextView answer(ViewGroup parent, String words) {
        return words(parent, words, 16, strong, 4);
    }

    /** A closed section on the first page: its name, one line about it, and › . The app opens the section. */
    public LinearLayout item(ViewGroup parent, String name, String about, View.OnClickListener open) {
        LinearLayout item = new LinearLayout(context);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setPadding(dp(16), dp(12), dp(16), dp(12));
        item.setMinimumHeight(dp(56));
        item.setGravity(android.view.Gravity.CENTER_VERTICAL);
        item.setBackground(touch(tile, line, 4));
        words(item, name + "  ›", 18, heading, 0).setPadding(0, 0, 0, 0);
        if (about != null && !about.isEmpty()) words(item, about, paper ? 16 : 14, text, 0).setPadding(0, dp(2), 0, 0);
        item.setContentDescription(about == null || about.isEmpty() ? name : name + ". " + about);
        item.setFocusable(true);
        item.setOnClickListener(open);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.bottomMargin = dp(8);
        parent.addView(item, place);
        return item;
    }

    /**
     * A tile (Art, 2027-01-01: separate and clearly marked, as in Sofia): two next to each other, or one over the whole width.
     * Child 0 is the picture, 1 the name, 2 the line about it. {@code icon} 0: no picture.
     */
    public LinearLayout tile(ViewGroup parent, int icon, String name, String about, boolean wide, View.OnClickListener open) {
        LinearLayout tile = new LinearLayout(context);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(16), dp(16), dp(16), dp(16));
        tile.setMinimumHeight(dp(icon == 0 ? 96 : 136));
        tile.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.ImageView picture = new android.widget.ImageView(context);
        if (icon == 0) {
            picture.setVisibility(View.GONE);
        } else {
            picture.setImageResource(icon);
        }
        LinearLayout.LayoutParams small = new LinearLayout.LayoutParams(dp(36), dp(36));
        small.bottomMargin = dp(8);
        tile.addView(picture, small);
        words(tile, name, 20, heading, 0).setPadding(0, 0, 0, 0);
        words(tile, about == null ? "" : about, paper ? 16 : 14, text, 0).setPadding(0, dp(2), 0, 0);
        tile.setContentDescription(name);
        tile.setFocusable(true);
        tile.setOnClickListener(open);
        mark(tile, false);

        View last = parent.getChildCount() == 0 ? null : parent.getChildAt(parent.getChildCount() - 1);
        LinearLayout pair = !wide && last instanceof LinearLayout && "pair".equals(last.getTag()) ? (LinearLayout) last : null;
        if (pair == null) {
            pair = new LinearLayout(context);
            pair.setTag(wide ? "wide" : "pair");
            LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
            place.bottomMargin = dp(12);
            parent.addView(pair, place);
        } else {
            pair.setTag("full");
        }
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, -1, 1);
        half.leftMargin = pair.getChildCount() == 0 ? 0 : dp(12);
        pair.addView(tile, half);
        return tile;
    }

    /** Something waits behind this tile: filled, so it is seen before anything is read. */
    public void mark(LinearLayout tile, boolean on) {
        int words = on ? background : heading;
        tile.setBackground(touch(on ? heading : this.tile, line, 12));
        ((android.widget.ImageView) tile.getChildAt(0)).setImageTintList(ColorStateList.valueOf(words));
        ((TextView) tile.getChildAt(1)).setTextColor(words);
        ((TextView) tile.getChildAt(2)).setTextColor(on ? background : text);
    }

    public Button button(ViewGroup parent, String words, View.OnClickListener tap) {
        Button view = new Button(context);
        view.setText(words);
        view.setAllCaps(false);
        view.setTextSize(17);
        view.setTextColor(new ColorStateList(new int[][]{OFF, ANY}, new int[]{faint, strong}));
        view.setMinHeight(dp(52));
        view.setStateListAnimator(null);
        view.setBackground(new InsetDrawable(touch(button, paper ? line : 0, 2), dp(4), dp(6), dp(4), dp(6)));
        view.setPadding(dp(12), dp(10), dp(12), dp(10));
        view.setOnClickListener(tap);
        parent.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    /** Set the tick first and the listener after it, or setting it counts as a tap. */
    public CheckBox check(ViewGroup parent, String words) {
        CheckBox view = new CheckBox(context);
        view.setText(words);
        view.setTextSize(16);
        view.setMinHeight(dp(48));
        view.setTextColor(new ColorStateList(new int[][]{OFF, ANY}, new int[]{faint, strong}));
        view.setButtonTintList(new ColorStateList(new int[][]{OFF, ANY}, new int[]{faint, heading}));
        if (paper) view.setBackground(null);
        parent.addView(view);
        return view;
    }

    /** A box to type in. The app sets the kind of keyboard, and hides a key or passcode. */
    public EditText field(ViewGroup parent, String hint) {
        EditText view = new EditText(context);
        view.setHint(hint);
        view.setTextSize(18);
        view.setTextColor(strong);
        view.setHintTextColor(faint);
        view.setSingleLine(true);
        view.setMinHeight(dp(52));
        view.setBackground(shape(tile, line, 4));
        view.setPadding(dp(12), dp(10), dp(12), dp(10));
        if (paper) {   // the app's theme would draw the cursor in its own colour
            GradientDrawable cursor = shape(strong, 0, 0);
            cursor.setSize(dp(2), 0);
            view.setTextCursorDrawable(cursor);
        }
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.topMargin = place.bottomMargin = dp(6);
        parent.addView(view, place);
        return view;
    }

    private TextView words(ViewGroup parent, String words, int size, int color, int above) {
        TextView view = new TextView(context);
        view.setText(words);
        view.setTextSize(size);
        view.setTextColor(color);
        if (paper && color == heading && size >= 18) view.setTypeface(Typeface.DEFAULT_BOLD);   // no gold there: weight marks a header
        view.setPadding(0, dp(above), 0, dp(4));
        parent.addView(view);
        return view;
    }

    /** Colour: Android's ripple. BOOX: turns grey while pressed, with no animation. */
    private Drawable touch(int fill, int edge, int corner) {
        StateListDrawable states = new StateListDrawable();
        if (paper) states.addState(PRESSED, shape(0xFFCCCCCC, edge, corner));
        states.addState(OFF, shape(tile, paper ? faint : 0, corner));
        states.addState(ANY, shape(fill, edge, corner));
        return paper ? states : new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), states, null);
    }

    private GradientDrawable shape(int fill, int edge, int corner) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(corner));
        if (edge != 0) shape.setStroke(dp(paper ? 2 : 1), edge);
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
