package org.amnezia.awg.rust;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import org.json.*;
import static android.view.ViewGroup.LayoutParams.*;

/** Renderer for Rust's declarative view tree. Dimensions use dp and text uses sp. */
final class NativeViews {
    private static final int WHITE = 0xffedf3fa, MUTED = 0xffa8b6c5, MINT = 0xff80e1bf;
    private static final int ACCENT = 0xffb3d2ff, PANEL = 0xff19212b, SELECTED = 0xff203d42;
    private final MainActivity host;
    TextView traffic;
    ScrollView listScroll, detailScroll;
    NativeViews(MainActivity host) { this.host = host; }

    int dp(int n) { return Math.round(host.getResources().getDisplayMetrics().density * n); }

    private void rounded(View v, int color, int radius, boolean click) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        v.setBackground(click ? new RippleDrawable(ColorStateList.valueOf(0x28ffffff),bg,null) : bg);
    }

    private void bind(View view, JSONObject model) {
        String action = model.optString("action");
        if (action.isEmpty()) return;
        String name = model.optString("name");
        view.setFocusable(true);
        view.setOnClickListener(v -> host.event(action, name, "", null));
    }

    View inflate(JSONObject m) throws JSONException {
        String kind = m.getString("type");
        String style = m.optString("style");
        if (kind.equals("switch")) {
            Switch sw = new Switch(host);
            sw.setChecked(m.getBoolean("checked"));
            sw.setContentDescription(m.getString("name"));
            sw.setMinHeight(dp(52));
            sw.setMinWidth(dp(54));
            // The service determines checked state, including cancelled permission prompts.
            sw.setOnCheckedChangeListener((v, b) -> {
                if (b != m.optBoolean("checked")) {
                    v.setChecked(!b);
                    host.event(m.optString("action"),m.optString("name"),"",null);
                }
            });
            return sw;
        }
        if (kind.equals("text") || kind.equals("button")) {
            boolean button = kind.equals("button");
            TextView t = button ? new Button(host) : new TextView(host);
            t.setText(m.getString("text"));
            t.setAllCaps(false);
            t.setGravity(Gravity.CENTER_VERTICAL | (button ? Gravity.CENTER_HORIZONTAL : Gravity.START));
            t.setIncludeFontPadding(false);
            t.setLineSpacing(dp(2),1f);
            int color = WHITE, size = 16, pad = 2, edge = 0;
            boolean medium = button;
            switch (style) {
                case "heading": size = 23; medium = true; edge = 4; break;
                case "title": size = 21; medium = true; pad = 8; break;
                case "name": size = 18; medium = true; break;
                case "label": size = 13; color = MUTED; medium = true; pad = 6; break;
                case "traffic": traffic = t; size = 13; color = MUTED; break;
                case "note": color = MUTED; size = 15; break;
                case "positive": size = 15; color = MINT; break;
                case "value": t.setTextIsSelectable(true); break;
                case "primary": color = 0xff082a22; break;
                case "danger": color = 0xffffb4ab; break;
                default: if (button) color = ACCENT;
            }
            if (button) {
                boolean primary = style.equals("primary"), plain = style.equals("plain");
                rounded(t, primary ? MINT : plain ? Color.TRANSPARENT : 0xff253140, 16, true);
                edge = plain ? 10 : 16;
                pad = 10;
                t.setMinWidth(dp(48));
                t.setMinHeight(dp(primary ? 54 : 48));
                t.setStateListAnimator(null);
                bind(t,m);
            }
            t.setPadding(dp(edge),dp(pad),dp(edge),dp(pad));
            t.setTextSize(size);
            t.setTextColor(color);
            if (medium) t.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            return t;
        }
        JSONArray children = m.getJSONArray("children");
        if (kind.equals("scroll")) {
            ScrollView scroll = new ScrollView(host);
            if (m.optBoolean("details")) detailScroll = scroll;
            else listScroll = scroll;
            scroll.setClipToPadding(true);
            scroll.addView(inflate(children.getJSONObject(0)),MATCH_PARENT,WRAP_CONTENT);
            return scroll;
        }
        boolean horizontal = kind.equals("bar") || kind.equals("horizontal") || kind.equals("row");
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (horizontal) box.setGravity(Gravity.CENTER_VERTICAL);
        int inset = kind.equals("card") || kind.equals("row") ? 16 : kind.equals("screen") ? 16 : 0;
        int top = kind.equals("screen") ? 6 : inset;
        box.setPadding(dp(inset),dp(top),dp(inset),dp(inset));
        if (kind.equals("card") || kind.equals("row")) {
            rounded(box, m.optBoolean("selected") ? SELECTED : PANEL, 20, kind.equals("row"));
            bind(box,m);
        }
        boolean panes = kind.equals("horizontal");
        for (int i=0; i<children.length(); ++i) {
            JSONObject child = children.getJSONObject(i);
            int weight = child.optInt("weight");
            int width = horizontal ? (weight > 0 ? 0 : WRAP_CONTENT) : MATCH_PARENT;
            int height = horizontal ? (panes ? MATCH_PARENT : WRAP_CONTENT) : (weight > 0 ? 0 : WRAP_CONTENT);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width,height,weight);
            if (i > 0) {
                int gap = dp(panes ? 16 : kind.equals("field") || child.optString("type").equals("text") ? 2 : 10);
                if (horizontal) lp.setMarginStart(gap);
                else lp.topMargin = gap;
            }
            box.addView(inflate(child),lp);
        }
        return box;
    }
}
