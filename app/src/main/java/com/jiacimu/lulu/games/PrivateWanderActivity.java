package com.jiacimu.lulu.games;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.io.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import org.json.JSONObject;

/** Isolated offline WebView. Imported packs contain only local JSON and binary models, never executable pages. */
public final class PrivateWanderActivity extends Activity {
    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private static final String START = ORIGIN + "/assets/wander/index.html";
    private static final Set<String> APP_FILES = new HashSet<>(Arrays.asList(
        "index.html", "play.js", "wandering.css", "jar.svg", "potion.svg",
        "dance-salsa.json", "dance-turn.json", "dance-hands.json"));
    private static final ExecutorService PACK_IO = Executors.newSingleThreadExecutor();
    private WanderPackStore local, bundled;
    private WebView web;
    private WanderRolePort rolePort;
    private boolean preparing, leaving;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        local=new WanderPackStore(getFilesDir(),false);
        bundled=new WanderPackStore(getFilesDir(),true);
        prepareGame();
    }

    private void prepareGame(){
        if(preparing||leaving)return;
        preparing=true;
        showStatus("正在进入与你漫游…",true,false);
        PACK_IO.execute(()->{
            try{bundled.recover();}catch(IOException ignored){}
            try{local.recover();}catch(IOException ignored){}
            try(InputStream marker=getAssets().open("wander/self-use.marker")){
                if(marker.read()>=0){
                    long stamp=getPackageManager().getPackageInfo(getPackageName(),0).lastUpdateTime;
                    bundled.ensureBundle(()->getAssets().open("wander/bundled-private.zip"),Long.toString(stamp));
                }
            }catch(Exception ignored){/* Keep the previously verified pack. */}
            final WanderPackStore selected=bundled.canPlay()?bundled:local.canPlay()?local:null;
            runOnUiThread(()->{
                preparing=false;
                if(isFinishing()||isDestroyed()||leaving)return;
                if(selected!=null)openGame(selected);
                else showStatus("这个版本暂时不能打开街区。你的游戏进度没有改动。",false,false);
            });
        });
    }

    private int dp(int value){return Math.round(getResources().getDisplayMetrics().density*value);}
    private void showStatus(String message,boolean loading,boolean retry){
        closeRolePort();
        destroyWeb();
        LinearLayout panel=new LinearLayout(this);
        panel.setBackgroundColor(Color.WHITE);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(24),dp(16),dp(24),dp(16));
        if(loading){
            ProgressBar progress=new ProgressBar(this);
            progress.setIndeterminateTintList(ColorStateList.valueOf(Color.DKGRAY));
            panel.addView(progress);
        }
        TextView description=new TextView(this);
        description.setGravity(Gravity.CENTER);
        description.setTextColor(Color.DKGRAY);
        description.setPadding(0,dp(12),0,dp(12));
        description.setText(message);
        panel.addView(description);
        if(retry){
            Button again=new Button(this);again.setText("再试一次");
            again.setOnClickListener(v->prepareGame());panel.addView(again);
        }
        Button close=new Button(this);close.setText("返回游戏列表");
        close.setOnClickListener(v->requestExit());panel.addView(close);
        setContentView(panel);
    }

    private void requestExit(){
        if(leaving||isFinishing())return;
        leaving=true;
        final WebView current=web;
        if(current==null){finish();return;}
        // Reuse the page's existing checkpoint/cleanup handler before destroying
        // the WebView. If the renderer is stuck, never trap the player here.
        final Runnable fallback=()->{if(!isFinishing())finish();};
        current.postDelayed(fallback,400);
        try{
            current.evaluateJavascript("window.dispatchEvent(new Event('pagehide'))",result->{
                current.removeCallbacks(fallback);
                if(!isFinishing())finish();
            });
        }catch(RuntimeException ignored){fallback.run();}
    }

    private static String mime(String s) {
        return s.endsWith(".html")?"text/html":s.endsWith(".json")?"application/json":
            s.endsWith(".glb")?"model/gltf-binary":s.endsWith(".css")?"text/css":
            s.endsWith(".svg")?"image/svg+xml":"text/javascript";
    }

    private WebResourceResponse loadResource(Uri uri, File selected) {
        if("https".equals(uri.getScheme())&&"appassets.androidplatform.net".equals(uri.getHost())&&(uri.getPort()==-1||uri.getPort()==443)) {
            String path=uri.getPath();
            try {
                if(path!=null&&path.startsWith("/assets/wander/")) {
                    String name=path.substring("/assets/wander/".length());
                    if(APP_FILES.contains(name))return new WebResourceResponse(mime(name),"UTF-8",getAssets().open("wander/"+name));
                } else if(path!=null&&path.startsWith("/wanderpack/")) {
                    String name=path.substring("/wanderpack/".length());
                    if(WanderPackStore.isPackFile(name))return new WebResourceResponse(mime(name),name.endsWith(".json")?"UTF-8":null,new FileInputStream(new File(selected,name)));
                }
            } catch(IOException ignored){}
        }
        return new WebResourceResponse("text/plain","UTF-8",404,"Not Found",Collections.emptyMap(),
            new ByteArrayInputStream(new byte[0]));
    }

    private void destroyWeb() {
        WebView old=web;web=null;
        if(old==null)return;
        android.view.ViewParent parent=old.getParent();
        if(parent instanceof android.view.ViewGroup)((android.view.ViewGroup)parent).removeView(old);
        old.destroy();
    }

    private void closeRolePort() {
        if(rolePort!=null){rolePort.close();rolePort=null;}
    }

    private void openGame(WanderPackStore selected) {
        if(leaving||web!=null)return;
        final File selectedDirectory=selected.directory();
        web=new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setCacheMode(android.webkit.WebSettings.LOAD_NO_CACHE);
        web.getSettings().setAllowFileAccess(false);web.getSettings().setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest req) {return loadResource(req.getUrl(),selectedDirectory);}
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest req) {return !START.equals(req.getUrl().toString());}
            @Override public void onReceivedError(WebView view,WebResourceRequest req,android.webkit.WebResourceError error) {
                if(req.isForMainFrame()&&view==web&&!isFinishing()&&!isDestroyed()){
                    if(!leaving)showStatus("游戏页面没有打开，可以再试一次。",false,true);
                }
            }
            @Override public boolean onRenderProcessGone(WebView view,android.webkit.RenderProcessGoneDetail detail){
                if(view==web&&!isFinishing()&&!isDestroyed()){
                    if(!leaving)showStatus("游戏画面中断了，进度还在，可以再试一次。",false,true);
                }
                return true;
            }
        });
        if(androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)){
            rolePort=new WanderRolePort(this);
            rolePort.setMeetingInvitation(
                getIntent().getStringExtra("wander_invite_role"),
                getIntent().getStringExtra("wander_invite_id")
            );
            final WanderRolePort port=rolePort;
            androidx.webkit.WebViewCompat.addWebMessageListener(web,"WanderRoleNative",Collections.singleton(ORIGIN),
                (view,msg,origin,main,reply)->{
                    if(!main||view!=web||!("https".equals(origin.getScheme())&&"appassets.androidplatform.net".equals(origin.getHost())&&(origin.getPort()==-1||origin.getPort()==443))||rolePort!=port)return;
                    String raw=msg.getData();
                    if(raw==null||raw.length()>4096)return;
                    try{port.request(new JSONObject(raw),result->{
                        if(view==web&&rolePort==port&&!isFinishing())reply.postMessage(result.toString());
                    });}catch(Exception ignored){}
                });
        }
        FrameLayout container=new FrameLayout(this);
        container.addView(web,new FrameLayout.LayoutParams(-1,-1));
        Button exit=new Button(this);
        exit.setAllCaps(false);
        exit.setText("退出游戏");
        exit.setTextColor(Color.WHITE);
        exit.setTextSize(12);
        exit.setPadding(dp(10),0,dp(10),0);
        GradientDrawable border=new GradientDrawable();
        border.setColor(0xEE222222);border.setCornerRadius(dp(9));
        border.setStroke(dp(1),0x66FFFFFF);
        exit.setBackground(border);
        exit.setOnClickListener(v->requestExit());
        FrameLayout.LayoutParams exitBounds=new FrameLayout.LayoutParams(dp(84),dp(44),Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        exitBounds.topMargin=dp(6);
        container.addView(exit,exitBounds);
        setContentView(container);
        web.loadUrl(START);
    }

    @Override protected void onPause(){
        if(rolePort!=null)rolePort.setForeground(false);
        if(web!=null){
            // Multi-window pause need not hide the document. Target this WebView only.
            try{web.evaluateJavascript("window.dispatchEvent(new Event('wander-pause'))",null);}
            catch(RuntimeException ignored){ /* WebView is already shutting down. */ }
            web.onPause();
        }
        super.onPause();
    }
    @Override protected void onResume(){super.onResume();if(web!=null)web.onResume();if(rolePort!=null)rolePort.setForeground(true);}
    @Override public void onBackPressed(){requestExit();}
    @Override protected void onDestroy(){closeRolePort();destroyWeb();super.onDestroy();}
}
