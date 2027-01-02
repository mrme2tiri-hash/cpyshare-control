package local.tablet.companion;

import android.app.*;
import android.view.*;
import android.widget.*;
import android.text.*;
import java.io.*;
import java.util.*;

final class Help {
    private static final Map<String,String[]> topics = new LinkedHashMap<>();
    private static final Map<String,String> brief = new HashMap<>();
    private static void load(Activity a) {
        if (!topics.isEmpty()) return;
        try (BufferedReader summary = new BufferedReader(new InputStreamReader(a.getAssets().open("brief.tsv"), "UTF-8"))) {
            String line;
            while ((line = summary.readLine()) != null) {
                String[] row = line.split("\t", 2);
                if (row.length == 2) brief.put(row[0], row[1]);
            }
        } catch (IOException ignored) {}
        try (BufferedReader in = new BufferedReader(new InputStreamReader(a.getAssets().open("help.tsv"), "UTF-8"))) {
            String line;
            while ((line = in.readLine()) != null) {
                String[] row = line.split("\t", 3);
                if (row.length == 3) topics.put(row[0], row);
            }
        } catch (IOException ignored) { }
    }

    static void question(Activity a, LinearLayout row, String key, int color) {
        Button b = new Button(a);
        b.setTag(Help.class);
        b.setText("?");
        // Keep the 48 dp touch target, but draw a compact ring inside it.
        float density = a.getResources().getDisplayMetrics().density;
        int inset = Math.round(13 * density);
        int stroke = Math.max(1, Math.round(density));
        b.setTextSize(14);
        b.setSingleLine(true);
        b.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_DIP);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setTextColor(color);
        android.graphics.drawable.GradientDrawable badge = new android.graphics.drawable.GradientDrawable();
        badge.setColor(android.graphics.Color.TRANSPARENT);
        badge.setStroke(stroke, color);
        badge.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        b.setBackground(new android.graphics.drawable.InsetDrawable(badge, inset));
        b.setStateListAnimator(null);
        b.setOnFocusChangeListener((v,focus) -> {
            badge.setStroke(focus ? stroke * 2 : stroke, color);
            badge.setColor(focus ? (color & 0x00ffffff) | 0x22000000 : android.graphics.Color.TRANSPARENT);
        });
        b.setContentDescription("Help · " + key);
        b.setOnClickListener(v -> {
            load(a);
            String[] t = topics.get(key);
            if (t == null) return;
            new AppDialog(a).setTitle(t[1]).setMessage(brief.getOrDefault(key, t[2]))
                    .setPositiveButton("OK", null).setNeutralButton("FAQ", (d,i) -> answer(a, t)).show();
        });
        int size = Math.round(48 * density);
        b.setPadding(0,0,0,0);
        row.addView(b, size, size);
    }

    private static void answer(Activity a, String[] t) {
        new AppDialog(a).setTitle(t[1]).setMessage(t[2])
                .setPositiveButton("OK", null).setNeutralButton("All questions", (d,i) -> faq(a)).show();
    }

    static void faq(Activity a) {
        load(a);
        LinearLayout body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = (int)(16 * a.getResources().getDisplayMetrics().density);
        body.setPadding(pad,0,pad,0);
        EditText search = new EditText(a);
        search.setHint("Search questions and answers");
        search.setSingleLine(true);
        body.addView(search);
        ScrollView scroll = new ScrollView(a);
        LinearLayout items = new LinearLayout(a);
        items.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(items);
        body.addView(scroll, new LinearLayout.LayoutParams(-1,0,1));
        if (!DirectAudioActivity.isTV(a)) {
            Button guide = new Button(a);
            guide.setText("Preview controls and gestures");
            guide.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            guide.setTag("preview controls and gestures tap hold long press drag buttons back home rotate mixer headphones pip floating window resize");
            guide.setOnClickListener(v -> PreviewGuide.reference(a));
            items.addView(guide);
        }
        for (String[] t : topics.values()) {
            Button q = new Button(a);
            q.setAllCaps(false);
            q.setText(t[1]);
            q.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            q.setTag((t[1]+" "+t[2]).toLowerCase(Locale.ROOT));
            q.setOnClickListener(v -> new AppDialog(a).setTitle(t[1])
                    .setMessage(t[2]).setPositiveButton("OK", null).show());
            items.addView(q);
        }
        TextView empty = new TextView(a);
        empty.setText("No matching questions.");
        empty.setVisibility(View.GONE);
        body.addView(empty);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int i,int n,int k) {}
            public void onTextChanged(CharSequence s,int i,int n,int k) {}
            public void afterTextChanged(Editable s) {
                String term = s.toString().trim().toLowerCase(Locale.ROOT);
                boolean found = false;
                for (int i=0;i<items.getChildCount();i++) {
                    View v = items.getChildAt(i);
                    boolean match = v.getTag().toString().contains(term);
                    found |= match;
                    v.setVisibility(match ? View.VISIBLE : View.GONE);
                }
                empty.setVisibility(found ? View.GONE : View.VISIBLE);
                scroll.scrollTo(0,0);
            }
        });
        AlertDialog dialog = new AppDialog(a).setTitle("Frequently asked questions")
                .setView(body).setNegativeButton("Save log", (d,i) -> AppLog.save(a)).setPositiveButton("Close",null).setNeutralButton("About",(d,i) ->
                    new AppDialog(a).setTitle(a.getPackageName().endsWith(".alpha") ? "cpyshare Alpha · 0.15.0-alpha.7" : "cpyshare control · 0.14.4")
                    .setNeutralButton("Save log", (dialogButton,which) -> AppLog.save(a))
                    .setMessage("Save log exports recent app diagnostics as a text file.\n\nBuilt with scrcpy, Android Debug Bridge, adblib, libadb-android, Conscrypt, Bouncy Castle, spake2-android (LGPL v3), ZXing and Audio Share.\n\ngithub.com/mrme2tiri-hash/cpyshare-control")
                    .setPositiveButton("OK",null).show()).show();
        dialog.getWindow().setLayout(-1, (int)(a.getResources().getDisplayMetrics().heightPixels * .86));
    }
}
