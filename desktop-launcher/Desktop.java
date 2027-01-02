package local.cpyshare.desktop;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.util.*;

public final class Desktop extends Activity {
    private final List<ResolveInfo> apps = new ArrayList<>();
    private final List<ResolveInfo> recent = new ArrayList<>();
    private final List<ResolveInfo> shown = new ArrayList<>();
    private LinearLayout bar;
    private WindowManager manager;
    private boolean attached;
    private int display;
    private EditText search;
    private TextView heading;
    private int presses;
    private boolean moving;

    // Android can move the existing setup activity instead of calling onCreate again.
    private boolean displayChanged() {
        if (!moving && getWindowManager().getDefaultDisplay().getDisplayId() != display) {
            moving = true;
            recreate();
        }
        return moving;
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        displayChanged();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (heading != null && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            heading.setText("Display " + display + "  ·  Presses " + (++presses));
        }
        return super.dispatchTouchEvent(event);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView text(String title, int size) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xffedf5ff);
        t.setTextSize(size);
        t.setPadding(dp(12),dp(8),dp(12),dp(8));
        return t;
    }
    private Button button(String title, View.OnClickListener action) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(title);
        b.setTextColor(0xffb5d8ff);
        b.setBackgroundColor(0xff21354b);
        b.setOnClickListener(action);
        return b;
    }
    private void permission(View view) {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            Toast.makeText(this,"Open Settings → Special app access → Display over other apps → cpyshare Desktop",Toast.LENGTH_LONG).show();
        }
    }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        display = getWindowManager().getDefaultDisplay().getDisplayId();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff0e1621);
        root.setOnApplyWindowInsetsListener((v,i)->{
            v.setPadding(dp(12),i.getSystemWindowInsetTop(),dp(12),i.getSystemWindowInsetBottom());
            return i;
        });
        setContentView(root);
        heading = text("cpyshare Desktop  ·  Display " + display, 20);
        root.addView(heading);
        if (display == Display.DEFAULT_DISPLAY) {
            root.addView(text("On Linux, open Desktop → Android desktop. This launcher runs on that separate display. To keep the taskbar above apps, allow Display over other apps for cpyshare Desktop.",16));
            root.addView(button("Open taskbar permissions",this::permission));
            return;
        }
        search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Search apps");
        root.addView(search);
        GridView grid = new GridView(this);
        grid.setColumnWidth(dp(132));
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setVerticalSpacing(dp(8));
        grid.setHorizontalSpacing(dp(8));
        root.addView(grid,new LinearLayout.LayoutParams(-1,0,1));
        grid.setAdapter(new BaseAdapter(){
            public int getCount(){return shown.size();}
            public Object getItem(int i){return shown.get(i);}
            public long getItemId(int i){return i;}
            public View getView(int i, View old, ViewGroup parent){
                ResolveInfo item=shown.get(i);
                TextView tile=old==null?text("",14):(TextView)old;
                tile.setGravity(Gravity.CENTER);
                tile.setSingleLine();
                tile.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tile.setText(item.loadLabel(getPackageManager()));
                android.graphics.drawable.Drawable icon=item.loadIcon(getPackageManager());
                icon.setBounds(0,0,dp(42),dp(42));
                tile.setCompoundDrawables(null,icon,null,null);
                tile.setCompoundDrawablePadding(dp(6));
                tile.setBackgroundColor(0xff192638);
                return tile;
            }
        });
        grid.setOnItemClickListener((p,v,i,id)->launch(shown.get(i)));
        search.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(android.text.Editable s){
                String query=s.toString().toLowerCase(Locale.ROOT);
                shown.clear();
                for(ResolveInfo item:apps)
                    if(item.loadLabel(getPackageManager()).toString().toLowerCase(Locale.ROOT).contains(query))
                        shown.add(item);
                ((BaseAdapter)grid.getAdapter()).notifyDataSetChanged();
            }
        });
        root.addView(text("Protected content may stay hidden. Check the app’s privacy settings on your tablet.",12));
        bar=new LinearLayout(this);
        bar.setBackgroundColor(0xff21354b);
        root.addView(bar,-1,dp(50));
        manager=getWindowManager();
    }
    private void launch(ResolveInfo item) {
        if (display==Display.DEFAULT_DISPLAY || !manager.getDefaultDisplay().isValid()) return;
        ActivityOptions options=ActivityOptions.makeBasic().setLaunchDisplayId(display);
        try {
            if(item==null){
                startActivity(new Intent(this,Desktop.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT|Intent.FLAG_ACTIVITY_SINGLE_TOP),options.toBundle());
                return;
            }
            ActivityInfo info=item.activityInfo;
            Intent intent=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(info.packageName,info.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent,options.toBundle());
            recent.removeIf(r->r.activityInfo.packageName.equals(info.packageName));
            recent.add(0,item);
            if(recent.size()>8)recent.remove(8);
            refreshBar();
        } catch(RuntimeException e) {
            Toast.makeText(this,"App unavailable on this display. Try the tablet.",Toast.LENGTH_LONG).show();
        }
    }
    private void refreshBar(){
        bar.removeAllViews();
        bar.addView(button("Apps",v->{search.setText("");launch(null);}));
        if(!attached)bar.addView(button("Enable taskbar",this::permission));
        HorizontalScrollView scroll=new HorizontalScrollView(this);
        LinearLayout buttons=new LinearLayout(this);
        for(ResolveInfo item:recent)
            buttons.addView(button(item.loadLabel(getPackageManager()).toString(),v->launch(item)));
        scroll.addView(buttons);
        bar.addView(scroll,new LinearLayout.LayoutParams(0,-1,1));
    }
    @Override protected void onResume(){
        super.onResume();
        if(displayChanged() || bar==null)return;
        apps.clear();
        apps.addAll(getPackageManager().queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0));
        apps.removeIf(r->getPackageName().equals(r.activityInfo.packageName));
        apps.sort(new ResolveInfo.DisplayNameComparator(getPackageManager()));
        search.setText(search.getText().toString());
        if(!attached && Settings.canDrawOverlays(this)){
            ViewGroup root=(ViewGroup)bar.getParent();
            root.removeView(bar);
            WindowManager.LayoutParams lp=new WindowManager.LayoutParams(-1,dp(50),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,PixelFormat.TRANSLUCENT);
            lp.gravity=Gravity.BOTTOM;
            try {
                manager.addView(bar,lp);
                attached=true;
                root.addView(new Space(this),-1,dp(50));
            }catch(RuntimeException e){root.addView(bar,-1,dp(50));}
        }
        refreshBar();
    }
    @Override protected void onDestroy(){
        if(attached)try{manager.removeViewImmediate(bar);}catch(RuntimeException ignored){}
        super.onDestroy();
    }
}
